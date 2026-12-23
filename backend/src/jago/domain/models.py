"""Core domain types. Pure Python, no I/O, so they run the same in CPython and in Pyodide."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from enum import Enum

JAKARTA = timezone(timedelta(hours=7), "WIB")


class Method(str, Enum):
    QRIS = "qris"
    TRANSFER = "transfer"
    PARTNER = "partner"  # GoPay, Tokopedia and other Jago partners
    TOPUP = "topup"  # e-wallet top-up
    CASHOUT = "cashout"  # cash withdrawal
    CARD = "card"  # debit card
    FEE = "fee"  # insufficient funds fee
    INCOMING = "incoming"
    SADAQAH = "sadaqah"


class Direction(str, Enum):
    OUT = "out"
    IN = "in"


class Status(str, Enum):
    PARSED = "parsed"
    NEEDS_REVIEW = "needs_review"
    IGNORED = "ignored"


class Role(str, Enum):
    OWNER = "owner"
    EDITOR = "editor"
    VIEWER = "viewer"

    @property
    def can_categorize(self) -> bool:
        return self in (Role.OWNER, Role.EDITOR)

    @property
    def is_owner(self) -> bool:
        return self is Role.OWNER


DEFAULT_CATEGORIES: list[tuple[str, str, str]] = [
    # (name, ledger account, icon)
    ("Food", "expenses:food", "restaurant"),
    ("Transportation", "expenses:transportation", "directions_car"),
    ("Charity", "expenses:charity", "volunteer_activism"),
    ("Entertainment", "expenses:entertainment", "movie"),
    ("Home", "expenses:home", "home"),
    ("Personal", "expenses:personal", "person"),
]


@dataclass(frozen=True)
class ParsedTransaction:
    """What the parser pulls out of one Jago mail.

    The only full account number it holds is ``source_account``, the owner's own pocket.
    """

    method: Method
    direction: Direction
    amount_idr: int
    occurred_at: datetime  # timezone-aware, UTC
    counterparty: str | None = None
    counterparty_bank: str | None = None
    account_last4: str | None = None  # last 4 digits of the other side's account, if shown
    pocket: str | None = None  # the user's own Jago pocket, e.g. "Main" or "SMA"
    own_account_last4: str | None = None
    # The owner's own Jago pocket number the money left (or reached, for money in), digits only.
    source_account: str | None = None
    partner: str | None = None  # GoPay, Tokopedia, ...
    merchant_location: str | None = None
    charity_category: str | None = None
    date_from_header: bool = False  # True when the mail had no date and the Date header was used

    @property
    def local_date(self) -> str:
        return self.occurred_at.astimezone(JAKARTA).date().isoformat()


@dataclass
class Transaction:
    id: str
    ledger_id: str
    source_message_id: str
    method: Method
    direction: Direction
    amount_idr: int
    occurred_at: datetime
    status: Status = Status.PARSED
    is_internal: bool = False
    counterparty: str | None = None
    counterparty_bank: str | None = None
    account_last4: str | None = None
    pocket: str | None = None
    source_account: str | None = None  # the owner's own Jago pocket number, digits only
    partner: str | None = None
    category_id: str | None = None
    categorized_by: str | None = None
    categorized_at: datetime | None = None
    note: str | None = None
    fixed_account: str | None = None  # ledger account for moves that never take a category
    version: int = 1
    # Set once the owner's phone has written the entry into the beancount journal.
    written_at: datetime | None = None
    updated_at: datetime | None = None

    @property
    def is_spending(self) -> bool:
        return (
            self.direction is Direction.OUT
            and not self.is_internal
            and self.method is not Method.TOPUP
            and self.status is not Status.IGNORED
        )

    @property
    def display_name(self) -> str:
        if self.counterparty:
            return self.counterparty
        if self.partner:
            return self.partner
        return {
            Method.CARD: "Debit card",
            Method.CASHOUT: "Cash withdrawal",
            Method.FEE: "Jago fee",
            Method.TOPUP: "E-wallet top-up",
        }.get(self.method, self.method.value)


@dataclass(frozen=True)
class Category:
    id: str
    ledger_id: str
    name: str
    hledger_account: str
    icon: str | None = None
    sort_order: int = 0
    archived: bool = False


@dataclass(frozen=True)
class Member:
    ledger_id: str
    user_id: str
    role: Role
    display_name: str | None = None
    notify: bool = True


@dataclass(frozen=True)
class User:
    id: str
    firebase_uid: str
    email: str | None
    display_name: str | None


@dataclass
class OwnerProfile:
    """Facts about the ledger owner that decide what counts as an internal move.

    Names are compared case-insensitively after collapsing spaces. They come from
    Worker config, never from mail content.
    """

    names: list[str] = field(default_factory=list)
    own_account_last4: list[str] = field(default_factory=list)
    own_ewallet_sources: list[str] = field(default_factory=lambda: ["gopay", "ovo", "dana", "shopeepay", "linkaja"])

    def is_owner_name(self, name: str | None) -> bool:
        if not name:
            return False
        norm = " ".join(name.upper().split())
        return any(norm == " ".join(n.upper().split()) for n in self.names if n)
