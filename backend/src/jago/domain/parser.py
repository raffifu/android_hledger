"""Parse Bank Jago transaction notification mails.

Jago sends single-part ``text/html`` mails (no plain-text part). Most templates carry a
"Transaction Summary" table of label/value rows; a few (debit card, insufficient funds
fee, pocket top-up from an e-wallet) only have the amount inside a sentence.

The parser is pure: give it the raw RFC 822 bytes, get back a ``ParseResult``.
The one full number it keeps is the owner's own Jago pocket number (``source_account``,
from the "From" row, or "To" for money in), so each transaction says which pocket it
used. It never keeps the other side's full account number, card PANs, terminal IDs or
merchant IDs.
"""

from __future__ import annotations

import email
import email.policy
import re
from dataclasses import dataclass
from datetime import datetime, timezone
from email.message import EmailMessage
from email.utils import parseaddr, parsedate_to_datetime
from html import unescape
from html.parser import HTMLParser

from .models import JAKARTA, Direction, Method, ParsedTransaction

PARSER_VERSION = "2"
JAGO_SENDER = "noreply@jago.com"
JAGO_DOMAIN = "jago.com"


class Outcome:
    TRANSACTION = "transaction"
    SKIPPED = "skipped"  # a known Jago mail that isn't a transaction (contact added, card news...)
    NEEDS_REVIEW = "needs_review"  # looks like money moved, but we couldn't read it
    REJECTED = "rejected"  # not really from Jago


@dataclass(frozen=True)
class MailMeta:
    message_id: str
    subject: str
    sender: str
    date: datetime | None
    dkim_ok: bool


@dataclass(frozen=True)
class ParseResult:
    outcome: str
    meta: MailMeta
    transaction: ParsedTransaction | None = None
    reason: str | None = None


# --------------------------------------------------------------------------- HTML


class _TableAndTextExtractor(HTMLParser):
    """Collects table rows (as lists of cell texts) and the visible text."""

    _SKIP = {"style", "script", "head", "title"}

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.rows: list[list[str]] = []
        self._row: list[str] | None = None
        self._cell: list[str] | None = None
        self._skip_depth = 0
        self._text: list[str] = []

    def handle_starttag(self, tag, attrs):
        if tag in self._SKIP:
            self._skip_depth += 1
        elif tag == "tr":
            self._row = []
        elif tag in ("td", "th"):
            self._cell = []
        elif tag in ("br", "p", "div"):
            self._text.append("\n")

    def handle_endtag(self, tag):
        if tag in self._SKIP:
            self._skip_depth = max(0, self._skip_depth - 1)
        elif tag in ("td", "th") and self._cell is not None:
            if self._row is not None:
                self._row.append(_clean(" ".join(self._cell)))
            self._cell = None
        elif tag == "tr" and self._row is not None:
            self.rows.append(self._row)
            self._row = None
        elif tag in ("p", "div"):
            self._text.append("\n")

    def handle_data(self, data):
        if self._skip_depth:
            return
        if self._cell is not None:
            self._cell.append(data)
        self._text.append(data)

    @property
    def text(self) -> str:
        return _clean("".join(self._text))


def _clean(s: str) -> str:
    return " ".join(unescape(s).replace("\xa0", " ").split())


def summary_fields(rows: list[list[str]]) -> dict[str, str]:
    """Label/value pairs from the summary table, labels normalised to lower case."""
    out: dict[str, str] = {}
    for row in rows:
        cells = [c for c in row if c]
        if len(cells) < 2:
            continue
        label = cells[0].rstrip(":").strip().lower()
        if label and label not in out and len(label) <= 40:
            out[label] = cells[1]
    return out


# --------------------------------------------------------------------------- values

_AMOUNT_RE = re.compile(r"Rp\s*(?:Rp\s*)?([0-9][0-9.]*)(?:,(\d{1,2}))?", re.IGNORECASE)
_DATE_RE = re.compile(
    r"(\d{1,2})\s+([A-Za-z]+)\s+(\d{4}),?\s+(\d{1,2})[:.](\d{2})(?:\s*(WIB|WITA|WIT))?",
)
_MONTHS = {
    m: i
    for i, names in enumerate(
        [
            ("january", "januari", "jan"),
            ("february", "februari", "feb"),
            ("march", "maret", "mar"),
            ("april", "apr"),
            ("may", "mei"),
            ("june", "juni", "jun"),
            ("july", "juli", "jul"),
            ("august", "agustus", "aug", "agu"),
            ("september", "sep", "sept"),
            ("october", "oktober", "oct", "okt"),
            ("november", "nov"),
            ("december", "desember", "dec", "des"),
        ],
        start=1,
    )
    for m in names
}
_TZ_OFFSET = {"WIB": 7, "WITA": 8, "WIT": 9}


def parse_amount(text: str | None) -> int | None:
    """``Rp 126.000``, ``Rp300.000`` and ``Rp Rp5.000`` → whole rupiah. Cents are dropped."""
    if not text:
        return None
    m = _AMOUNT_RE.search(text)
    if not m:
        return None
    digits = m.group(1).replace(".", "")
    return int(digits) if digits else None


def parse_jakarta_datetime(text: str | None) -> datetime | None:
    """``06 December 2026, 18:45 WIB`` (comma optional) → aware UTC datetime."""
    if not text:
        return None
    m = _DATE_RE.search(text)
    if not m:
        return None
    day, month_name, year, hour, minute, zone = m.groups()
    month = _MONTHS.get(month_name.lower())
    if not month:
        return None
    from datetime import timedelta

    tz = timezone(timedelta(hours=_TZ_OFFSET.get(zone or "WIB", 7)))
    local = datetime(int(year), month, int(day), int(hour), int(minute), tzinfo=tz)
    return local.astimezone(timezone.utc)


def last4(text: str | None) -> str | None:
    """Last four digits of the longest digit run, never more."""
    if not text:
        return None
    runs = re.findall(r"\d{4,}", text)
    if not runs:
        return None
    return max(runs, key=len)[-4:]


def split_account(value: str | None) -> tuple[str | None, str | None, str | None]:
    """``NAME BANK • 123456`` → (name, bank, last4). ``SMA • 123456`` → (SMA, None, last4).

    The name part keeps everything before the last word; the last word is the bank.
    When there's no bullet the whole value is treated as a name or a bare number.
    """
    if not value:
        return None, None, None
    if "•" in value:
        left, _, right = value.rpartition("•")
        left = left.strip()
        digits = last4(right)
        parts = left.split()
        if len(parts) >= 2:
            return " ".join(parts[:-1]), parts[-1], digits
        return (left or None), None, digits
    if re.fullmatch(r"[\d\s\-+]+", value):
        return None, None, last4(value)
    return value.strip(), None, None


def account_number(value: str | None) -> str | None:
    """The owner's own pocket number from ``SDC • 100000005678`` or a bare ``100000005678``.

    Only the part after the bullet counts, so a name with digits in it is never taken for
    the number. Runs shorter than six digits aren't account numbers.
    """
    if not value:
        return None
    part = value.rpartition("•")[2]
    runs = re.findall(r"\d{6,}", part)
    return max(runs, key=len) if runs else None


def strip_merchant_id(name: str | None) -> str | None:
    """QRIS ``To`` is ``MERCHANT NAME 936009...``: drop the trailing merchant ID."""
    if not name:
        return None
    cleaned = re.sub(r"\s+\d{8,}\s*$", "", name).strip()
    return cleaned or None


def _strip_phone(name: str) -> str:
    return re.sub(r"\s*\+?\d{6,}.*$", "", name).strip(" .")


# --------------------------------------------------------------------------- subjects

_EMOJI_RE = re.compile(
    "[\U0001f000-\U0001faff☀-➿️‍]+",
)


def clean_subject(subject: str) -> str:
    return " ".join(_EMOJI_RE.sub(" ", subject or "").split())


_SUBJECTS: list[tuple[re.Pattern[str], Method]] = [
    (re.compile(r"^You have made a payment to (?P<merchant>.+)$", re.I), Method.QRIS),
    (re.compile(r"^You have made a transfer\b", re.I), Method.TRANSFER),
    (re.compile(r"^You have made a transaction via (?P<partner>.+)$", re.I), Method.PARTNER),
    (re.compile(r"^You have done an e-?Wallet top ?up\b", re.I), Method.TOPUP),
    (re.compile(r"^You have withdrawn cash\b", re.I), Method.CASHOUT),
    (re.compile(r"^You have made a transaction using your debit card\b", re.I), Method.CARD),
    (re.compile(r"^You've been charged an insufficient funds fee\b", re.I), Method.FEE),
    (re.compile(r"^Yay! You've received some money\b", re.I), Method.INCOMING),
    (re.compile(r"^Your Jago Pocket has received some money(?: from (?P<source>.+))?$", re.I), Method.INCOMING),
    (re.compile(r"^Thank you for giving Sadaqah\b", re.I), Method.SADAQAH),
]


def classify_subject(subject: str) -> tuple[Method | None, dict[str, str]]:
    s = clean_subject(subject)
    for pattern, method in _SUBJECTS:
        m = pattern.search(s)
        if m:
            return method, {k: v.strip() for k, v in m.groupdict().items() if v}
    return None, {}


# --------------------------------------------------------------------------- mail


def _html_body(msg: EmailMessage) -> str:
    part = msg.get_body(preferencelist=("html", "plain"))
    if part is None:
        return ""
    content = part.get_content()
    if part.get_content_type() == "text/plain":
        # Wrap plain text so the same extractor works on both.
        from html import escape

        return "<p>" + escape(content).replace("\n", "<br>") + "</p>"
    return content


def dkim_passes(auth_results: list[str], domain: str = JAGO_DOMAIN) -> bool:
    """True when an Authentication-Results header added by Gmail shows DKIM pass for ``domain``.

    Only headers stamped by ``mx.google.com`` count: anything a sender adds itself is ignored.
    """
    for header in auth_results:
        h = " ".join(header.split())
        if not h.lower().startswith("mx.google.com"):
            continue
        for m in re.finditer(r"dkim=(\w+)\s+header\.(?:i|d)=@?([\w.-]+)", h, re.I):
            result, signer = m.group(1).lower(), m.group(2).lower()
            if result == "pass" and (signer == domain or signer.endswith("." + domain)):
                return True
    return False


def read_meta(msg: EmailMessage, fallback_id: str = "") -> MailMeta:
    sender = parseaddr(str(msg.get("From", "")))[1].lower()
    try:
        date = parsedate_to_datetime(str(msg["Date"])) if msg.get("Date") else None
        if date is not None and date.tzinfo is None:
            date = date.replace(tzinfo=timezone.utc)
    except (TypeError, ValueError):
        date = None
    auth = [str(h) for h in msg.get_all("Authentication-Results", [])]
    message_id = str(msg.get("Message-Id", "") or "").strip() or fallback_id
    return MailMeta(
        message_id=message_id,
        subject=clean_subject(str(msg.get("Subject", ""))),
        sender=sender,
        date=date.astimezone(timezone.utc) if date else None,
        dkim_ok=dkim_passes(auth),
    )


def parse_email(raw: bytes, fallback_id: str = "", require_dkim: bool = True) -> ParseResult:
    msg = email.message_from_bytes(raw, policy=email.policy.default)
    assert isinstance(msg, EmailMessage)
    meta = read_meta(msg, fallback_id)

    if meta.sender != JAGO_SENDER:
        return ParseResult(Outcome.REJECTED, meta, reason="sender is not Jago")
    if require_dkim and not meta.dkim_ok:
        return ParseResult(Outcome.REJECTED, meta, reason="no DKIM pass for jago.com")

    method, groups = classify_subject(meta.subject)
    extractor = _TableAndTextExtractor()
    # Cutting <head>, <style> and <script> with one C-speed regex keeps the pure-Python
    # HTMLParser off most of the bytes, which matters under the 10 ms Worker CPU limit.
    extractor.feed(_NOISE_RE.sub(" ", _html_body(msg)))
    extractor.close()
    fields = summary_fields(extractor.rows)
    text = extractor.text

    if method is None:
        if "transaction summary" in text.lower() or "amount" in fields:
            return ParseResult(Outcome.NEEDS_REVIEW, meta, reason="unknown subject with transaction details")
        return ParseResult(Outcome.SKIPPED, meta, reason="not a transaction mail")

    try:
        txn = _BUILDERS[method](fields, text, groups, meta)
    except _Missing as e:
        return ParseResult(Outcome.NEEDS_REVIEW, meta, reason=f"missing {e}")
    return ParseResult(Outcome.TRANSACTION, meta, transaction=txn)


_NOISE_RE = re.compile(r"<(head|style|script)\b.*?</\1\s*>|<!--.*?-->", re.I | re.S)


class _Missing(Exception):
    pass


def _need(value, what: str):
    if value is None or value == "":
        raise _Missing(what)
    return value


def _when(fields: dict[str, str], meta: MailMeta, *labels: str) -> tuple[datetime, bool]:
    for label in labels:
        dt = parse_jakarta_datetime(fields.get(label))
        if dt:
            return dt, False
    return _need(meta.date, "date"), True


# --------------------------------------------------------------------------- builders


def _qris(fields, text, groups, meta) -> ParsedTransaction:
    amount = _need(parse_amount(fields.get("amount")), "amount")
    when, from_header = _when(fields, meta, "transaction date")
    merchant = strip_merchant_id(fields.get("to")) or groups.get("merchant")
    # Newer QRIS mails show a bare pocket number, older ones "SDC • 5056...".
    pocket, _, own4 = split_account(fields.get("from"))
    return ParsedTransaction(
        method=Method.QRIS,
        direction=Direction.OUT,
        amount_idr=amount,
        occurred_at=when,
        counterparty=merchant,
        pocket=pocket,
        own_account_last4=own4,
        source_account=account_number(fields.get("from")),
        partner=fields.get("acquirer name"),
        merchant_location=fields.get("merchant location"),
        date_from_header=from_header,
    )


def _transfer(fields, text, groups, meta) -> ParsedTransaction:
    amount = _need(parse_amount(fields.get("amount")), "amount")
    when, from_header = _when(fields, meta, "transaction date")
    pocket, _, own4 = split_account(fields.get("from"))
    name, bank, acct4 = split_account(fields.get("to"))
    return ParsedTransaction(
        method=Method.TRANSFER,
        direction=Direction.OUT,
        amount_idr=amount,
        occurred_at=when,
        counterparty=name,
        counterparty_bank=bank,
        account_last4=acct4,
        pocket=pocket,
        own_account_last4=own4,
        source_account=account_number(fields.get("from")),
        date_from_header=from_header,
    )


def _partner(fields, text, groups, meta) -> ParsedTransaction:
    amount = _need(parse_amount(fields.get("amount")), "amount")
    when, from_header = _when(fields, meta, "transaction date")
    pocket, _, own4 = split_account(fields.get("source of fund"))
    return ParsedTransaction(
        method=Method.PARTNER,
        direction=Direction.OUT,
        amount_idr=amount,
        occurred_at=when,
        partner=fields.get("jago partner") or groups.get("partner"),
        pocket=pocket,
        own_account_last4=own4,
        source_account=account_number(fields.get("source of fund")),
        date_from_header=from_header,
    )


def _topup(fields, text, groups, meta) -> ParsedTransaction:
    amount = _need(parse_amount(fields.get("amount")), "amount")
    when, from_header = _when(fields, meta, "transaction date")
    return ParsedTransaction(
        method=Method.TOPUP,
        direction=Direction.OUT,
        amount_idr=amount,
        occurred_at=when,
        counterparty="E-wallet",
        account_last4=last4(fields.get("to")),
        own_account_last4=last4(fields.get("from")),
        source_account=account_number(fields.get("from")),
        date_from_header=from_header,
    )


def _cashout(fields, text, groups, meta) -> ParsedTransaction:
    amount = _need(parse_amount(fields.get("amount")), "amount")
    when, from_header = _when(fields, meta, "transaction date")
    return ParsedTransaction(
        method=Method.CASHOUT,
        direction=Direction.OUT,
        amount_idr=amount,
        occurred_at=when,
        date_from_header=from_header,
    )


_CARD_RE = re.compile(r"transaction of\s+(Rp\s*[\d.,]+)\s+using your Jago debit card", re.I)


def _card(fields, text, groups, meta) -> ParsedTransaction:
    m = _CARD_RE.search(text)
    amount = _need(parse_amount(m.group(1) if m else fields.get("amount")), "amount")
    return ParsedTransaction(
        method=Method.CARD,
        direction=Direction.OUT,
        amount_idr=amount,
        occurred_at=_need(meta.date, "date"),
        date_from_header=True,
    )


_FEE_RE = re.compile(r"charged a fee of\s+((?:Rp\s*)+[\d.,]+)(?:.*?\bat\s+(.+?)\s*\.(?:\s|$))?", re.I | re.S)


def _fee(fields, text, groups, meta) -> ParsedTransaction:
    m = _FEE_RE.search(text)
    amount = _need(parse_amount(m.group(1) if m else None), "amount")
    merchant = _strip_phone(m.group(2)) if m and m.group(2) else None
    return ParsedTransaction(
        method=Method.FEE,
        direction=Direction.OUT,
        amount_idr=amount,
        occurred_at=_need(meta.date, "date"),
        counterparty=f"Insufficient funds fee ({merchant})" if merchant else "Insufficient funds fee",
        date_from_header=True,
    )


_POCKET_IN_RE = re.compile(r"has received\s+(Rp\s*[\d.,]+)\s+from\s+(?:a|an)?\s*(.+?)\s+account", re.I)


def _incoming(fields, text, groups, meta) -> ParsedTransaction:
    if "amount" in fields:
        amount = _need(parse_amount(fields.get("amount")), "amount")
        when, from_header = _when(fields, meta, "transaction date")
        name, bank, acct4 = split_account(fields.get("from"))
        pocket, _, own4 = split_account(fields.get("to"))
        return ParsedTransaction(
            method=Method.INCOMING,
            direction=Direction.IN,
            amount_idr=amount,
            occurred_at=when,
            counterparty=name,
            counterparty_bank=bank,
            account_last4=acct4,
            pocket=pocket,
            own_account_last4=own4,
            source_account=account_number(fields.get("to")),
            date_from_header=from_header,
        )
    m = _POCKET_IN_RE.search(text)
    amount = _need(parse_amount(m.group(1) if m else None), "amount")
    source = (m.group(2).strip() if m else None) or groups.get("source")
    return ParsedTransaction(
        method=Method.INCOMING,
        direction=Direction.IN,
        amount_idr=amount,
        occurred_at=_need(meta.date, "date"),
        counterparty=source,
        partner=source,
        date_from_header=True,
    )


def _sadaqah(fields, text, groups, meta) -> ParsedTransaction:
    amount = _need(parse_amount(fields.get("amount")), "amount")
    when, from_header = _when(fields, meta, "date & time", "transaction date")
    pocket_value = fields.get("from pocket")
    _, pocket, own4 = split_account(pocket_value)  # "OWNER NAME POCKET • 123" → pocket is the last word
    return ParsedTransaction(
        method=Method.SADAQAH,
        direction=Direction.OUT,
        amount_idr=amount,
        occurred_at=when,
        counterparty=fields.get("to") or "Sadaqah",
        pocket=pocket,
        own_account_last4=own4,
        source_account=account_number(pocket_value),
        charity_category=fields.get("category"),
        date_from_header=from_header,
    )


_BUILDERS = {
    Method.QRIS: _qris,
    Method.TRANSFER: _transfer,
    Method.PARTNER: _partner,
    Method.TOPUP: _topup,
    Method.CASHOUT: _cashout,
    Method.CARD: _card,
    Method.FEE: _fee,
    Method.INCOMING: _incoming,
    Method.SADAQAH: _sadaqah,
}


def local_time(dt: datetime) -> datetime:
    return dt.astimezone(JAKARTA)
