"""Use cases. Each service takes its ports in the constructor and holds no global state."""

from __future__ import annotations

import hashlib
import logging
import secrets
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timedelta
from typing import Any

from ..domain.classify import CashMode, classify, merchant_key
from ..domain.journal import monthly_summary, render_journal
from ..domain.models import (
    DEFAULT_CATEGORIES,
    JAKARTA,
    Category,
    Direction,
    Member,
    OwnerProfile,
    Role,
    Status,
    Transaction,
    User,
)
from ..domain.parser import PARSER_VERSION, Outcome, parse_email
from ..infrastructure.repository import Repository
from .ports import BlobStore, Clock, MailSource, Notifier

log = logging.getLogger("jago")


class AppError(Exception):
    status = 400


class NotFound(AppError):
    status = 404


class Forbidden(AppError):
    status = 403


class Conflict(AppError):
    status = 409


@dataclass
class Settings:
    ledger_id: str = "main"
    ledger_name: str = "Family"
    # Emails that become the ledger owner on first sign-in. Everyone else needs an invite.
    owner_emails: list[str] = field(default_factory=list)
    owner: OwnerProfile = field(default_factory=OwnerProfile)
    cash_mode: CashMode = CashMode.ASSET
    require_dkim: bool = True
    keep_raw_mail: bool = True
    resync_days: int = 3
    # Mails parsed per request. Parsing costs about 2 to 7 ms of CPU each under Pyodide,
    # and the free plan stops a request at 10 ms, so the default is one.
    mails_per_run: int = 1


def new_id() -> str:
    return uuid.uuid4().hex


def hash_code(code: str) -> str:
    return hashlib.sha256(code.strip().upper().encode()).hexdigest()


def month_range(month: str) -> tuple[datetime, datetime]:
    """'2026-12' → [start, end) in UTC, using Jakarta month boundaries."""
    year, mon = (int(x) for x in month.split("-"))
    start = datetime(year, mon, 1, tzinfo=JAKARTA)
    end = datetime(year + (mon == 12), mon % 12 + 1, 1, tzinfo=JAKARTA)
    return start, end


# ---------------------------------------------------------------------------- members


@dataclass
class Session:
    user: User
    member: Member | None
    # SHA-256 of the phone's token, so a phone can set its own push endpoint or unpair itself.
    device: str | None = None

    def require(self, can_categorize: bool = False, owner: bool = False) -> Member:
        if self.member is None:
            raise Forbidden("This phone isn't paired with the ledger any more. Pair it again with a new code.")
        if owner and not self.member.role.is_owner:
            raise Forbidden("Only the owner can do this.")
        if can_categorize and not self.member.role.can_categorize:
            raise Forbidden("Viewers can't change transactions.")
        return self.member


def hash_token(token: str) -> str:
    return hashlib.sha256(token.strip().encode()).hexdigest()


CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # no 0/O or 1/I mix-ups when typed


def new_code(length: int = 8) -> str:
    return "".join(secrets.choice(CODE_ALPHABET) for _ in range(length))


async def wake_phones(repo: Repository, notifier: Notifier | None, ledger_id: str) -> int:
    """Sends the content-free "sync" wake-up to every paired phone that should hear about changes."""
    if notifier is None:
        return 0
    endpoints = await repo.push_endpoints(ledger_id)
    if not endpoints:
        return 0
    gone = await notifier.wake(endpoints)
    await repo.drop_push_endpoints(gone)
    return len(endpoints) - len(gone)


class MemberService:
    """Phones pair with a one-time code and get a token of their own; there is no other sign-in.

    The owner makes a pairing code with the admin token (``/setup/pair``). Family members get an
    invite code from the owner's phone. Either code works once, in ``POST /pair``.
    """

    PAIRING_MINUTES = 15
    INVITE_HOURS = 48

    def __init__(self, repo: Repository, clock: Clock, settings: Settings, push_hosts: list[str] | None = None):
        self.repo, self.clock, self.settings = repo, clock, settings
        self.push_hosts = push_hosts if push_hosts is not None else ["ntfy.sh"]

    async def session_for_token(self, token: str) -> Session | None:
        h = hash_token(token)
        user_id = await self.repo.device_user(h)
        if user_id is None:
            return None
        user = await self.repo.user(user_id)
        if user is None:
            return None
        return Session(user, await self.repo.membership(self.settings.ledger_id, user_id), h)

    async def create_pairing_code(self) -> tuple[str, datetime]:
        """For the owner's own phone. Only reachable with the admin token."""
        code = new_code()
        expires = self.clock.now() + timedelta(minutes=self.PAIRING_MINUTES)
        await self.repo.insert_pairing_code(hash_code(code), expires)
        return code, expires

    async def pair(self, code: str, device_name: str | None) -> tuple[str, Session]:
        now = self.clock.now()
        ledger = self.settings.ledger_id
        h = hash_code(code)
        name = (" ".join((device_name or "").split())[:60]) or None
        if await self.repo.claim_pairing_code(h, now):
            await CategoryService(self.repo, self.clock, self.settings).ensure_ledger()
            owner_id = await self.repo.owner_user_id(ledger)
            if owner_id is None:
                email = self.settings.owner_emails[0] if self.settings.owner_emails else None
                user = User(new_id(), "device:" + new_id(), email, "Owner")
                await self.repo.insert_user(user, now)
                await self.repo.add_member(ledger, user.id, Role.OWNER, now)
                await self.repo.audit(ledger, user.id, "member.owner_joined", user.id, {}, now)
            else:
                user = await self.repo.user(owner_id)  # type: ignore[assignment]
                assert user is not None
        elif await self.repo.invite_is_open(h, now):
            user = User(new_id(), "device:" + new_id(), None, name)
            await self.repo.insert_user(user, now)
            claimed = await self.repo.claim_invite(h, user.id, now)
            if claimed is None:  # someone used the same code a moment earlier
                await self.repo.delete_user(user.id)
                raise NotFound("That code is wrong, used or expired.")
            ledger_id, role = claimed
            await self.repo.add_member(ledger_id, user.id, role, now)
            await self.repo.audit(ledger_id, user.id, "member.joined", user.id, {"role": role.value}, now)
        else:
            raise NotFound("That code is wrong, used or expired.")
        token = secrets.token_urlsafe(32)
        await self.repo.insert_device_token(hash_token(token), user.id, name, now)
        await self.repo.audit(ledger, user.id, "device.paired", user.id, {"name": name}, now)
        return token, Session(user, await self.repo.membership(ledger, user.id), hash_token(token))

    async def unpair(self, session: Session) -> None:
        if session.device:
            await self.repo.revoke_device(session.device, self.clock.now())

    async def set_push_endpoint(self, session: Session, endpoint: str | None) -> None:
        from ..infrastructure.push import endpoint_allowed

        session.require()
        if endpoint is not None and not endpoint_allowed(endpoint, self.push_hosts):
            raise AppError("That push address isn't on an allowed push server (see PUSH_HOSTS).")
        if session.device:
            await self.repo.set_push_endpoint(session.device, endpoint)

    async def create_invite(self, session: Session, role: Role) -> tuple[str, datetime]:
        session.require(owner=True)
        if role is Role.OWNER:
            raise AppError("Invites can be for editors or viewers only.")
        code = new_code()
        expires = self.clock.now() + timedelta(hours=self.INVITE_HOURS)
        await self.repo.insert_invite(hash_code(code), self.settings.ledger_id, role, session.user.id, expires)
        await self.repo.audit(self.settings.ledger_id, session.user.id, "invite.created", None, {"role": role.value}, self.clock.now())
        return code, expires

    async def members(self, session: Session) -> list[Member]:
        session.require()
        return await self.repo.members(self.settings.ledger_id)

    async def update_member(self, session: Session, user_id: str, role: Role | None, notify: bool | None) -> None:
        if user_id == session.user.id and role is None:
            session.require()  # anyone can change their own notifications
        else:
            session.require(owner=True)
            if role is Role.OWNER or user_id == session.user.id:
                raise AppError("The owner role can't be moved here.")
        if not await self.repo.update_member(self.settings.ledger_id, user_id, role, notify):
            raise NotFound("No such member.")
        await self.repo.audit(
            self.settings.ledger_id, session.user.id, "member.updated", user_id,
            {"role": role.value if role else None, "notify": notify}, self.clock.now(),
        )  # fmt: skip

    async def remove_member(self, session: Session, user_id: str) -> None:
        session.require(owner=True)
        if not await self.repo.remove_member(self.settings.ledger_id, user_id):
            raise NotFound("No such member, or it's the owner.")
        # Their phones stop working at once.
        await self.repo.revoke_user_devices(user_id, self.clock.now())
        await self.repo.audit(self.settings.ledger_id, session.user.id, "member.removed", user_id, {}, self.clock.now())


# ---------------------------------------------------------------------------- categories


class CategoryService:
    def __init__(self, repo: Repository, clock: Clock, settings: Settings):
        self.repo, self.clock, self.settings = repo, clock, settings

    async def ensure_ledger(self) -> None:
        if await self.repo.ensure_ledger(self.settings.ledger_id, self.settings.ledger_name, self.clock.now()):
            for i, (name, account, icon) in enumerate(DEFAULT_CATEGORIES):
                await self.repo.insert_category(Category(new_id(), self.settings.ledger_id, name, account, icon, i))

    async def list(self, session: Session, include_archived: bool = False) -> list[Category]:
        session.require()
        return await self.repo.categories(self.settings.ledger_id, include_archived)

    async def create(self, session: Session, name: str, icon: str | None, account: str | None) -> Category:
        session.require(owner=True)
        name = " ".join(name.split())
        if not name:
            raise AppError("A category needs a name.")
        if await self.repo.category_by_name(self.settings.ledger_id, name):
            raise Conflict("A category with that name already exists.")
        existing = await self.repo.categories(self.settings.ledger_id, include_archived=True)
        cat = Category(
            new_id(), self.settings.ledger_id, name, account or _account_for(name), icon,
            max((c.sort_order for c in existing), default=-1) + 1,
        )  # fmt: skip
        await self.repo.insert_category(cat)
        await self.repo.audit(self.settings.ledger_id, session.user.id, "category.created", cat.id, {"name": name}, self.clock.now())
        return cat

    async def update(self, session: Session, category_id: str, **changes: Any) -> Category:
        session.require(owner=True)
        cat = await self.repo.category(self.settings.ledger_id, category_id)
        if cat is None:
            raise NotFound("No such category.")
        allowed = {k: v for k, v in changes.items() if v is not None and k in ("name", "icon", "hledger_account", "sort_order", "archived")}
        if "hledger_account" in allowed and not str(allowed["hledger_account"]).startswith("expenses:"):
            raise AppError("Category accounts must start with expenses:")
        updated = Category(**{**cat.__dict__, **allowed})
        await self.repo.update_category(updated)
        await self.repo.audit(self.settings.ledger_id, session.user.id, "category.updated", cat.id, {k: str(v) for k, v in allowed.items()}, self.clock.now())
        return updated


def _account_for(name: str) -> str:
    slug = "".join(ch if ch.isalnum() else "-" for ch in name.lower()).strip("-")
    return f"expenses:{slug or 'other'}"


# ---------------------------------------------------------------------------- intake


@dataclass
class IngestResult:
    outcome: str
    reason: str | None = None
    transaction_id: str | None = None
    duplicate: bool = False
    notified: int = 0


class IngestService:
    def __init__(
        self,
        repo: Repository,
        clock: Clock,
        settings: Settings,
        blobs: BlobStore | None = None,
        notifier: Notifier | None = None,
    ):
        self.repo, self.clock, self.settings = repo, clock, settings
        self.blobs, self.notifier = blobs, notifier

    async def ingest(self, gmail_id: str, raw: bytes) -> IngestResult:
        ledger = self.settings.ledger_id
        if await self.repo.raw_email_seen(gmail_id):
            return IngestResult("duplicate", duplicate=True)
        now = self.clock.now()
        result = parse_email(raw, fallback_id=f"<gmail-{gmail_id}>", require_dkim=self.settings.require_dkim)

        r2_key = None
        if self.blobs is not None and self.settings.keep_raw_mail and result.outcome != Outcome.SKIPPED:
            r2_key = f"raw/{gmail_id}.eml"
            await self.blobs.put(r2_key, raw, "message/rfc822")

        fresh = await self.repo.insert_raw_email(
            gmail_id, result.meta.message_id, ledger, result.outcome, result.reason, PARSER_VERSION, r2_key, now
        )
        if not fresh:
            return IngestResult("duplicate", duplicate=True)

        if result.outcome == Outcome.NEEDS_REVIEW:
            await self.repo.audit(ledger, "system", "mail.needs_review", gmail_id, {"reason": result.reason}, now)
        if result.outcome != Outcome.TRANSACTION:
            return IngestResult(result.outcome, result.reason)

        parsed = result.transaction
        assert parsed is not None
        c = classify(parsed, self.settings.owner, self.settings.cash_mode)
        txn = Transaction(
            id=new_id(),
            ledger_id=ledger,
            source_message_id=result.meta.message_id,
            method=parsed.method,
            direction=parsed.direction,
            amount_idr=parsed.amount_idr,
            occurred_at=parsed.occurred_at,
            is_internal=c.is_internal,
            counterparty=parsed.counterparty,
            counterparty_bank=parsed.counterparty_bank,
            account_last4=parsed.account_last4,
            pocket=parsed.pocket,
            source_account=parsed.source_account,
            partner=parsed.partner,
            fixed_account=c.fixed_account,
        )
        if c.auto_category:
            cat = await self.repo.category_by_name(ledger, c.auto_category)
            if cat:
                txn.category_id, txn.categorized_by, txn.categorized_at = cat.id, "system", now
        elif c.needs_category:
            key = merchant_key(txn.display_name)
            rule = await self.repo.rule_for(ledger, key) if key else None
            if rule:
                txn.category_id, txn.categorized_by, txn.categorized_at = rule, "rule", now

        if not await self.repo.insert_transaction(txn, now):
            return IngestResult("duplicate", duplicate=True)
        await self.repo.audit(ledger, "system", "txn.created", txn.id, {"reason": c.reason, "rule": txn.categorized_by}, now)

        # Every new transaction goes to the owner's journal, so every one wakes the phones,
        # not only those that need a category. The wake-up carries no details.
        notified = await wake_phones(self.repo, self.notifier, ledger)
        return IngestResult(Outcome.TRANSACTION, transaction_id=txn.id, notified=notified)


class SyncService:
    """Pulls new Jago mail from one Gmail account through its history, and keeps its watch alive."""

    def __init__(
        self, repo: Repository, clock: Clock, settings: Settings, mail: MailSource, ingest: IngestService, email: str
    ):
        self.repo, self.clock, self.settings, self.mail, self.ingest = repo, clock, settings, mail, ingest
        self.email = email.lower()

    async def sync(self, max_messages: int | None = None) -> dict[str, Any]:
        if max_messages is None:
            max_messages = self.settings.mails_per_run
        ledger = self.settings.ledger_id
        conn = await self.repo.gmail_account(ledger, self.email)
        if conn is None:
            return {"status": "not_connected"}
        now = self.clock.now()
        renewed = None
        expires = conn.get("watch_expires_at")
        if not expires or datetime.fromisoformat(expires.replace("Z", "+00:00")) - now < timedelta(hours=24):
            history_id, watch_expiry = await self.mail.watch()
            renewed = watch_expiry
            if not conn.get("history_id"):
                conn["history_id"] = history_id

        history_id = conn.get("history_id")
        new_history = history_id
        ids: list[str]
        changes = await self.mail.changed_message_ids(history_id) if history_id else None
        if changes is None:
            ids = await self.mail.recent_message_ids(self.settings.resync_days)
        else:
            ids, new_history = changes

        counts: dict[str, int] = {}
        pending = [i for i in ids if not await self.repo.raw_email_seen(i)]
        # Parse only a few mails per request to stay inside the free plan's CPU limit.
        # Mails already stored are skipped above, and the history id moves on only once
        # everything is in, so the next push or cron run picks up where this one stopped.
        for gmail_id in pending[:max_messages]:
            raw = await self.mail.raw_message(gmail_id)
            res = await self.ingest.ingest(gmail_id, raw)
            counts[res.outcome] = counts.get(res.outcome, 0) + 1
        finished = len(pending) <= max_messages
        await self.repo.update_sync_state(
            ledger, self.email, new_history if finished else history_id, self.clock.now(), None, renewed
        )
        return {"status": "ok", "processed": counts, "left": max(0, len(pending) - max_messages)}


# ---------------------------------------------------------------------------- transactions


class TransactionService:
    def __init__(self, repo: Repository, clock: Clock, settings: Settings, notifier: Notifier | None = None):
        self.repo, self.clock, self.settings, self.notifier = repo, clock, settings, notifier

    async def queue(self, session: Session, since: datetime | None, limit: int = 200) -> list[Transaction]:
        """For the owner's phone, which writes every transaction into the beancount journal."""
        session.require(owner=True)
        return await self.repo.queue(self.settings.ledger_id, since, limit)

    async def mark_written(self, session: Session, txn_id: str, skipped: bool = False) -> Transaction:
        session.require(owner=True)
        txn = await self.get(session, txn_id)
        if await self.repo.mark_written(self.settings.ledger_id, txn.id, session.user.id, skipped, self.clock.now()):
            # Other phones clear their notification for it.
            await wake_phones(self.repo, self.notifier, self.settings.ledger_id)
        updated = await self.repo.transaction(self.settings.ledger_id, txn_id)
        assert updated is not None
        return updated

    async def inbox(self, session: Session) -> list[Transaction]:
        session.require()
        return await self.repo.transactions(self.settings.ledger_id, inbox_only=True, limit=200)

    async def list(self, session: Session, month: str | None = None, limit: int = 200) -> list[Transaction]:
        session.require()
        start, end = month_range(month) if month else (None, None)
        return await self.repo.transactions(self.settings.ledger_id, start, end, limit=limit)

    async def get(self, session: Session, txn_id: str) -> Transaction:
        session.require()
        txn = await self.repo.transaction(self.settings.ledger_id, txn_id)
        if txn is None:
            raise NotFound("No such transaction.")
        return txn

    async def history(self, session: Session, txn_id: str) -> list[dict[str, Any]]:
        await self.get(session, txn_id)
        return await self.repo.audit_entries(self.settings.ledger_id, txn_id)

    async def categorize(
        self,
        session: Session,
        txn_id: str,
        category_id: str | None,
        expected_version: int,
        note: str | None = None,
        remember: bool = True,
        ignore: bool = False,
    ) -> Transaction:
        session.require(can_categorize=True)
        txn = await self.get(session, txn_id)
        if txn.version != expected_version:
            raise Conflict("Someone else changed this transaction just now.")
        if txn.fixed_account and category_id:
            raise AppError("This transaction isn't spending, so it doesn't take a category.")
        if category_id is not None:
            cat = await self.repo.category(self.settings.ledger_id, category_id)
            if cat is None or cat.archived:
                raise NotFound("No such category.")
        new_note = txn.note if note is None else (" ".join(note.split())[:200] or None)
        status = Status.IGNORED if ignore else (Status.PARSED if txn.status is Status.IGNORED else txn.status)
        now = self.clock.now()
        ok = await self.repo.update_transaction_category(
            txn, expected_version, category_id if not ignore else txn.category_id, status, new_note,
            session.user.id, now, "txn.ignored" if ignore else "txn.categorized",
            {"from": txn.category_id, "to": category_id, "note_changed": new_note != txn.note},
        )  # fmt: skip
        if not ok:
            raise Conflict("Someone else changed this transaction just now, or it's already in the journal.")
        if remember and category_id and not ignore and txn.direction is Direction.OUT:
            key = merchant_key(txn.display_name)
            # Only remember real merchants, not one-off transfers to people.
            if key and txn.method.value in ("qris", "partner", "card"):
                await self.repo.upsert_rule(self.settings.ledger_id, key, category_id, session.user.id, now)
        # The first pick wins (the version check above); the owner's phone writes it, others clear.
        await wake_phones(self.repo, self.notifier, self.settings.ledger_id)
        updated = await self.repo.transaction(self.settings.ledger_id, txn_id)
        assert updated is not None
        return updated


class ReportService:
    def __init__(self, repo: Repository, settings: Settings):
        self.repo, self.settings = repo, settings

    async def journal(self, session: Session, start: datetime | None = None, end: datetime | None = None) -> str:
        session.require()
        cats = await self.repo.categories(self.settings.ledger_id, include_archived=True)
        txns = await self.repo.transactions(self.settings.ledger_id, start, end, limit=100_000)
        return render_journal(txns, {c.id: c.hledger_account for c in cats})

    async def summary(self, session: Session, month: str) -> dict[str, Any]:
        session.require()
        start, end = month_range(month)
        cats = await self.repo.categories(self.settings.ledger_id, include_archived=True)
        txns = await self.repo.transactions(self.settings.ledger_id, start, end, limit=100_000)
        totals = monthly_summary(txns, {c.id: c.name for c in cats})
        uncategorized = sum(1 for t in txns if t.is_spending and not t.category_id and not t.fixed_account)
        return {"month": month, "total_idr": sum(totals.values()), "by_category": totals, "uncategorized_count": uncategorized}
