"""Decide what a parsed Jago transaction means for the ledger.

The rules follow the decisions in the plan:
- transfers to the owner's own accounts, pocket moves and e-wallet top-ups are not spending;
- money coming back from the owner's own e-wallet is not income;
- Sadaqah counts as Charity, insufficient funds fees go to ``expenses:fees``;
- cash withdrawals are either an asset move (``assets:cash``, the default) or spending,
  depending on ``CashMode`` (still an open question in the plan).
"""

from __future__ import annotations

from dataclasses import dataclass
from enum import Enum

from .models import Direction, Method, OwnerProfile, ParsedTransaction


class CashMode(str, Enum):
    ASSET = "asset"  # withdrawals move money to assets:cash; spend the cash later by hand
    SPENDING = "spending"  # withdrawals are spending and ask for a category


@dataclass(frozen=True)
class Classification:
    is_internal: bool  # money moving between the owner's own accounts
    needs_category: bool  # ask a family member to pick a category
    auto_category: str | None = None  # category name set without asking (e.g. Charity)
    fixed_account: str | None = None  # hledger account that never takes a category (fees, cash)
    reason: str = ""


def _norm(s: str | None) -> str:
    return " ".join((s or "").lower().split())


def classify(txn: ParsedTransaction, owner: OwnerProfile, cash_mode: CashMode = CashMode.ASSET) -> Classification:
    m = txn.method

    if m is Method.TOPUP:
        return Classification(True, False, fixed_account="assets:ewallet", reason="e-wallet top-up")

    if m is Method.TRANSFER:
        own_account = txn.account_last4 is not None and txn.account_last4 in owner.own_account_last4
        if owner.is_owner_name(txn.counterparty) or own_account:
            return Classification(True, False, fixed_account="assets:other-bank", reason="transfer to own account")
        return Classification(False, True, reason="transfer to someone else")

    if m is Method.CASHOUT:
        if cash_mode is CashMode.ASSET:
            return Classification(True, False, fixed_account="assets:cash", reason="cash withdrawal")
        return Classification(False, True, reason="cash withdrawal counted as spending")

    if m is Method.FEE:
        return Classification(False, False, fixed_account="expenses:fees", reason="bank fee")

    if m is Method.SADAQAH:
        return Classification(False, False, auto_category="Charity", reason="sadaqah counts as charity")

    if m is Method.INCOMING:
        source = _norm(txn.partner or txn.counterparty)
        if source and any(source == e or source.startswith(e + " ") for e in owner.own_ewallet_sources):
            return Classification(True, False, fixed_account="assets:ewallet", reason="back from own e-wallet")
        own_account = txn.account_last4 is not None and txn.account_last4 in owner.own_account_last4
        if owner.is_owner_name(txn.counterparty) or own_account:
            return Classification(True, False, fixed_account="assets:other-bank", reason="from own account")
        return Classification(False, False, fixed_account="income:transfers", reason="money received")

    # QRIS, partner payments (Tokopedia, GoPay checkout ...) and debit card: real spending.
    assert txn.direction is Direction.OUT
    return Classification(False, True, reason="spending")


def merchant_key(name: str | None) -> str | None:
    """Key used to remember a merchant's category. Ignores case, spacing and branch numbers."""
    n = _norm(name)
    if not n:
        return None
    # "indomaret 123 kemang" and "indomaret 456 kemang" both become "indomaret kemang"
    words = [w for w in n.split() if not w.isdigit()]
    return " ".join(words) or None
