"""Render transactions as an hledger journal.

Every Jago transaction becomes one entry with two postings: the Jago pocket it left or
reached, and the account on the other side (a category, income, cash, an e-wallet ...).
Amounts are whole Rupiah, so the journal declares ``IDR`` with dots between thousands and no decimals.
"""

from __future__ import annotations

import re
from collections.abc import Iterable, Mapping

from .models import JAKARTA, Direction, Method, Status, Transaction

UNCATEGORIZED = "expenses:uncategorized"
JOURNAL_HEADER = """\
; Bank Jago transactions exported by jago-spending-tracker.
; Run it locally, for example:  hledger -f jago.journal balance expenses -M
commodity IDR 1.000,
"""


def pocket_account(pocket: str | None) -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", (pocket or "main").lower()).strip("-") or "main"
    return f"assets:jago:{slug}"


def _account_slug(text: str | None) -> str:
    return re.sub(r"[^a-z0-9]+", "-", (text or "").lower()).strip("-")


def _description(text: str) -> str:
    # hledger treats "|" as a payee/note separator and ";" as a comment start.
    return " ".join(text.replace("|", "/").replace(";", ",").split())


def _comment(text: str) -> str:
    return " ".join(text.replace("\n", " ").split())


def other_account(txn: Transaction, category_accounts: Mapping[str, str]) -> str:
    """The posting opposite the Jago pocket."""
    fixed_account = txn.fixed_account
    if txn.category_id and txn.category_id in category_accounts:
        return category_accounts[txn.category_id]
    if fixed_account:
        if fixed_account == "assets:ewallet" and txn.partner:
            return f"assets:ewallet:{_account_slug(txn.partner)}"
        if fixed_account == "assets:other-bank" and txn.counterparty_bank:
            return f"assets:other-bank:{_account_slug(txn.counterparty_bank)}"
        return fixed_account
    if txn.direction is Direction.IN:
        return "income:transfers"
    return UNCATEGORIZED


def render_entry(txn: Transaction, category_accounts: Mapping[str, str]) -> str:
    date = txn.occurred_at.astimezone(JAKARTA).date().isoformat()
    mark = "*" if (txn.category_id or txn.fixed_account or txn.direction is Direction.IN) else "!"
    lines = [f"{date} {mark} {_description(txn.display_name)}"]
    tags = [f"jago:{txn.id}", f"method:{txn.method.value}"]
    if txn.note:
        lines[0] += f"  ; {_comment(txn.note)}"
    lines.append(f"    ; {', '.join(tags)}")
    pocket = pocket_account(txn.pocket)
    other = other_account(txn, category_accounts)
    amount = f"IDR {txn.amount_idr}"
    if txn.direction is Direction.OUT:
        lines.append(f"    {other}  {amount}")
        lines.append(f"    {pocket}")
    else:
        lines.append(f"    {pocket}  {amount}")
        lines.append(f"    {other}")
    return "\n".join(lines)


def render_journal(transactions: Iterable[Transaction], category_accounts: Mapping[str, str]) -> str:
    """One journal for the given transactions, oldest first; ignored ones are left out."""
    entries = [
        render_entry(t, category_accounts)
        for t in sorted(transactions, key=lambda t: (t.occurred_at, t.id))
        if t.status is not Status.IGNORED
    ]
    return JOURNAL_HEADER + "\n" + "\n\n".join(entries) + ("\n" if entries else "")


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
