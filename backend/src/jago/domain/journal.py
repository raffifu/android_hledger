"""Render transactions as a beancount journal.

Every Jago transaction becomes one entry with two postings: the Jago pocket it left or
reached, and the account on the other side (a category, income, cash, an e-wallet ...).
Amounts are whole Rupiah, written as plain numbers in ``IDR`` (``45000 IDR``), whatever
the journal's main currency is. Each entry carries ``jago: "<id>"`` metadata so it is
never written twice.
"""

from __future__ import annotations

import re
from collections.abc import Iterable, Mapping

from .models import JAKARTA, Direction, Method, Status, Transaction

UNCATEGORIZED = "expenses:uncategorized"
JOURNAL_HEADER = """\
option "operating_currency" "IDR"
; Bank Jago transactions exported by jago-spending-tracker.
; Run it locally, for example:  rledger check jago.beancount
"""


def pocket_account(pocket: str | None) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", (pocket or "main").lower()).strip("-") or "main"
    return f"assets:jago:{slug}"


def _account_slug(text: str | None) -> str:
    return re.sub(r"[^a-z0-9]+", "-", (text or "").lower()).strip("-")


def _beancount_account(account: str) -> str:
    # The Worker keeps lowercase names; beancount wants each part capitalised.
    return ":".join(part[:1].upper() + part[1:] for part in account.split(":"))


def _string(text: str | None) -> str:
    """A beancount string literal on one line."""
    flat = " ".join((text or "").split())
    return '"' + flat.replace("\\", "\\\\").replace('"', '\\"') + '"'


def other_account(txn: Transaction, category_accounts: Mapping[str, str]) -> str:
    """The posting opposite the Jago pocket."""
    fixed_account = txn.fixed_account
    if txn.category_id and txn.category_id in category_accounts:
        return category_accounts[txn.category_id]
    if fixed_account:
        # A name with no letters or digits slugs to "", which would leave a trailing colon.
        if fixed_account == "assets:ewallet" and _account_slug(txn.partner):
            return f"assets:ewallet:{_account_slug(txn.partner)}"
        if fixed_account == "assets:other-bank" and _account_slug(txn.counterparty_bank):
            return f"assets:other-bank:{_account_slug(txn.counterparty_bank)}"
        return fixed_account
    if txn.direction is Direction.IN:
        return "income:transfers"
    return UNCATEGORIZED


def _postings(txn: Transaction, category_accounts: Mapping[str, str]) -> tuple[str, str]:
    """(account with the amount, balancing account)."""
    pocket = _beancount_account(pocket_account(txn.pocket))
    other = _beancount_account(other_account(txn, category_accounts))
    return (other, pocket) if txn.direction is Direction.OUT else (pocket, other)


def render_entry(txn: Transaction, category_accounts: Mapping[str, str]) -> str:
    date = txn.occurred_at.astimezone(JAKARTA).date().isoformat()
    mark = "*" if (txn.category_id or txn.fixed_account or txn.direction is Direction.IN) else "!"
    first, second = _postings(txn, category_accounts)
    return "\n".join([
        f"{date} {mark} {_string(txn.display_name)} {_string(txn.note)}",
        f"  jago: {_string(txn.id)}",
        f"  method: {_string(txn.method.value)}",
        *([f"  source: {_string(txn.source_account)}"] if txn.source_account else []),
        f"  {first}  {txn.amount_idr} IDR",
        f"  {second}",
    ])


def render_journal(transactions: Iterable[Transaction], category_accounts: Mapping[str, str]) -> str:
    """One journal for the given transactions, oldest first; ignored ones are left out.

    It opens every account it uses, so the file passes ``rledger check`` on its own.
    """
    kept = sorted(
        (t for t in transactions if t.status is not Status.IGNORED), key=lambda t: (t.occurred_at, t.id)
    )
    accounts = sorted({a for t in kept for a in _postings(t, category_accounts)})
    opens = "".join(f"2000-01-01 open {a}\n" for a in accounts)
    entries = [render_entry(t, category_accounts) for t in kept]
    return JOURNAL_HEADER + "\n" + opens + "\n" + "\n\n".join(entries) + ("\n" if entries else "")


def monthly_summary(
    transactions: Iterable[Transaction],
    category_names: Mapping[str, str],
) -> dict[str, int]:
    """Spending per category name for the given transactions (already filtered to one month)."""
    totals: dict[str, int] = {}
    for t in transactions:
        if not t.is_spending:
            continue
        if t.method is Method.FEE:
            name = "Fees"
        elif t.category_id and t.category_id in category_names:
            name = category_names[t.category_id]
        else:
            name = "Uncategorized"
        totals[name] = totals.get(name, 0) + t.amount_idr
    return dict(sorted(totals.items(), key=lambda kv: -kv[1]))
