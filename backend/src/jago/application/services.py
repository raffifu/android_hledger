"""Use cases. Each service takes its ports in the constructor and holds no global state."""

from __future__ import annotations

import base64
import hashlib
import hmac
import logging
import re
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
    # The ledger made before per-person sign-in; its owner keeps it at their first Google sign-in.
    ledger_id: str = "main"
    ledger_name: str = "Family"
    # The only Google accounts that can sign in. Empty means nobody can.
    allowed_emails: list[str] = field(default_factory=list)
    # Names and own accounts that make a transfer internal: ``owner`` for everyone, plus each person's own.
    owner: OwnerProfile = field(default_factory=OwnerProfile)
    owners_by_email: dict[str, OwnerProfile] = field(default_factory=dict)
    cash_mode: CashMode = CashMode.ASSET
    require_dkim: bool = True
    keep_raw_mail: bool = True
    resync_days: int = 3
    # Mails parsed per request. Parsing costs about 2 to 7 ms of CPU each under Pyodide,
    # and the free plan stops a request at 10 ms, so the default is one.
    mails_per_run: int = 1


def profile_for(settings: Settings, email: str | None) -> OwnerProfile:
    """The facts that decide what is internal in the ledger fed by ``email``'s mailbox."""
    own = settings.owners_by_email.get((email or "").lower())
    if own is None:
        return settings.owner
    return OwnerProfile(
        names=settings.owner.names + own.names,
        own_account_last4=settings.owner.own_account_last4 + own.own_account_last4,
    )


def is_allowed(settings: Settings, email: str | None) -> bool:
    return bool(email) and email.lower() in {e.lower() for e in settings.allowed_emails}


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
    # SHA-256 of the phone's token, so a phone can set its own push endpoint or sign itself out.
    device: str | None = None

    def require(self, can_categorize: bool = False, owner: bool = False) -> Member:
        if self.member is None:
            raise Forbidden("This phone isn't signed in to a ledger any more. Sign in again.")
        if owner and not self.member.role.is_owner:
            raise Forbidden("Only the owner can do this.")
        if can_categorize and not self.member.role.can_categorize:
            raise Forbidden("Viewers can't change transactions.")
        return self.member

    @property
    def ledger_id(self) -> str:
        """The signed-in person's own ledger. Every query a phone makes is limited to it."""
        return self.require().ledger_id


def hash_token(token: str) -> str:
    return hashlib.sha256(token.strip().encode()).hexdigest()


def pkce_challenge(verifier: str) -> str:
    """RFC 7636 S256: base64url(SHA-256(verifier)) without padding."""
    digest = hashlib.sha256(verifier.encode("ascii")).digest()
    return base64.urlsafe_b64encode(digest).rstrip(b"=").decode()


PKCE_VERIFIER = re.compile(r"^[A-Za-z0-9\-._~]{43,128}$")
PKCE_CHALLENGE = re.compile(r"^[A-Za-z0-9_-]{43}$")
APP_STATE = re.compile(r"^[A-Za-z0-9_-]{16,128}$")


async def wake_phones(repo: Repository, notifier: Notifier | None, ledger_id: str) -> int:
    """Sends the content-free "sync" wake-up to every signed-in phone of the ledger's owner."""
    if notifier is None:
        return 0
    endpoints = await repo.push_endpoints(ledger_id)
    if not endpoints:
        return 0
    gone = await notifier.wake(endpoints)
    await repo.drop_push_endpoints(gone)
    return len(endpoints) - len(gone)


class AuthService:
    """Phones sign in with Google in the browser; the Worker then gives each phone a token of its own.

    The browser part (Google's code exchange and ID token) is in the API layer. This service keeps the
    one-time rows that tie the browser back to the app (PKCE), makes or finds each person's user and
    ledger, and turns tokens into sessions. Only addresses in ``allowed_emails`` get in, checked at
    sign-in and on every request.
    """

    AUTH_MINUTES = 10
    CODE_MINUTES = 2

    def __init__(self, repo: Repository, clock: Clock, settings: Settings, push_hosts: list[str] | None = None):
        self.repo, self.clock, self.settings = repo, clock, settings
        self.push_hosts = push_hosts if push_hosts is not None else ["ntfy.sh"]

    async def session_for_token(self, token: str) -> Session | None:
        h = hash_token(token)
        user_id = await self.repo.device_user(h)
        if user_id is None:
            return None
        user = await self.repo.user(user_id)
        if user is None or not is_allowed(self.settings, user.email):
            return None  # taken off the allow-list: this phone stops working at once
        ledger = await self.repo.owned_ledger(user_id)
        member = await self.repo.membership(ledger, user_id) if ledger else None
        return Session(user, member, h)

    # ------------------------------------------------------------------ the browser round trip

    async def start(self, app_state: str, app_challenge: str) -> tuple[str, str]:
        """Records a sign-in the app started. Returns the state and PKCE verifier for Google."""
        if not APP_STATE.match(app_state or ""):
            raise AppError("The app's sign-in state is missing or malformed.")
        if not PKCE_CHALLENGE.match(app_challenge or ""):
            raise AppError("The app's sign-in challenge is missing or malformed.")
        now = self.clock.now()
        await self.repo.purge_sign_ins(now)
        state = secrets.token_urlsafe(32)
        verifier = secrets.token_urlsafe(48)
        expires = now + timedelta(minutes=self.AUTH_MINUTES)
        await self.repo.insert_auth_request(hash_token(state), app_state, app_challenge, verifier, expires)
        return state, verifier

    async def claim(self, state: str) -> dict[str, Any] | None:
        """The sign-in Google came back for, once. None when it's unknown, used or expired."""
        return await self.repo.claim_auth_request(hash_token(state), self.clock.now())

    async def sign_in(self, google_sub: str, email: str) -> tuple[User, str]:
        """Finds or makes the user for a verified Google account and their own ledger."""
        email = email.lower()
        if not is_allowed(self.settings, email):
            raise Forbidden("That Google account isn't allowed to use this Worker.")
        now = self.clock.now()
        uid = "google:" + google_sub
        user = await self.repo.user_by_uid(uid)
        if user is None:
            user = await self._adopt_paired_owner(uid, email)
        if user is None:
            user = User(new_id(), uid, email, None)
            await self.repo.insert_user(user, now)
            # On a new install the first person gets the default ledger; everyone after gets their own.
            ledger = self.settings.ledger_id if await self.repo.owner_user_id(self.settings.ledger_id) is None else new_id()
            await CategoryService(self.repo, self.clock, self.settings).ensure_ledger(ledger, email)
            await self.repo.add_member(ledger, user.id, Role.OWNER, now)
            await self.repo.audit(ledger, user.id, "member.signed_up", user.id, {}, now)
        elif user.email != email:
            await self.repo.set_user_email(user.id, email)
            user = User(user.id, user.firebase_uid, email, user.display_name)
        ledger = await self.repo.owned_ledger(user.id)
        assert ledger is not None
        await CategoryService(self.repo, self.clock, self.settings).ensure_ledger(ledger, email)
        return user, ledger

    async def _adopt_paired_owner(self, uid: str, email: str) -> User | None:
        """The owner who paired with a code before sign-in existed keeps their ledger, by matching email."""
        owner_id = await self.repo.owner_user_id(self.settings.ledger_id)
        old = await self.repo.user(owner_id) if owner_id else None
        if old is None or not old.firebase_uid.startswith("device:"):
            return None
        first_allowed = self.settings.allowed_emails[0].lower() if self.settings.allowed_emails else None
        if (old.email or "").lower() != email and not (old.email is None and email == first_allowed):
            return None
        await self.repo.set_user_uid(old.id, uid, email)
        await self.repo.audit(self.settings.ledger_id, old.id, "member.signed_in_first", old.id, {}, self.clock.now())
        return User(old.id, uid, email, old.display_name)

    async def issue_app_code(self, user_id: str, app_challenge: str) -> str:
        code = secrets.token_urlsafe(32)
        expires = self.clock.now() + timedelta(minutes=self.CODE_MINUTES)
        await self.repo.insert_app_code(hash_token(code), user_id, app_challenge, expires)
        return code

    async def redeem(self, code: str, verifier: str, device_name: str | None) -> tuple[str, Session]:
        """The app trades the one-time code and its PKCE verifier for a token of its own."""
        now = self.clock.now()
        row = await self.repo.claim_app_code(hash_token(code), now)
        if row is None:
            raise NotFound("That sign-in code is wrong, used or expired. Sign in again.")
        if not PKCE_VERIFIER.match(verifier or "") or not hmac.compare_digest(pkce_challenge(verifier), row["app_challenge"]):
            raise Forbidden("That sign-in code belongs to another sign-in. Sign in again.")
        user = await self.repo.user(row["user_id"])
        if user is None or not is_allowed(self.settings, user.email):
            raise Forbidden("That Google account isn't allowed to use this Worker.")
        name = (" ".join((device_name or "").split())[:60]) or None
        token = secrets.token_urlsafe(32)
        await self.repo.insert_device_token(hash_token(token), user.id, name, now)
        ledger = await self.repo.owned_ledger(user.id)
        assert ledger is not None
        await self.repo.audit(ledger, user.id, "device.signed_in", user.id, {"name": name}, now)
        return token, Session(user, await self.repo.membership(ledger, user.id), hash_token(token))

    # ------------------------------------------------------------------ the phone's own settings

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

    DEVICE_ID_LENGTH = 16

    async def devices(self, session: Session) -> list[dict[str, Any]]:
        """The signed-in person's own phones. An id is the start of the token's hash, never the token."""
        session.require()
        return [
            {
                "id": d["token_hash"][: self.DEVICE_ID_LENGTH],
                "name": d["name"],
                "created_at": d["created_at"],
                "current": d["token_hash"] == session.device,
            }
            for d in await self.repo.devices_of(session.user.id)
        ]

    async def remove_device(self, session: Session, device_id: str) -> None:
        session.require()
        if not re.fullmatch(r"[0-9a-f]{%d}" % self.DEVICE_ID_LENGTH, device_id or ""):
            raise NotFound("No such phone.")
        if not await self.repo.revoke_user_device(session.user.id, device_id, self.clock.now()):
            raise NotFound("No such phone.")
        await self.repo.audit(session.ledger_id, session.user.id, "device.removed", None, {}, self.clock.now())


# ---------------------------------------------------------------------------- categories


class CategoryService:
    def __init__(self, repo: Repository, clock: Clock, settings: Settings):
        self.repo, self.clock, self.settings = repo, clock, settings

    async def ensure_ledger(self, ledger_id: str, name: str | None = None) -> None:
        """Makes the ledger with the default categories if it doesn't exist yet."""
        if await self.repo.ensure_ledger(ledger_id, name or self.settings.ledger_name, self.clock.now()):
            for i, (cat, account, icon) in enumerate(DEFAULT_CATEGORIES):
                await self.repo.insert_category(Category(new_id(), ledger_id, cat, account, icon, i))

    async def list(self, session: Session, include_archived: bool = False) -> list[Category]:
        session.require()
        return await self.repo.categories(session.ledger_id, include_archived)

    async def create(self, session: Session, name: str, icon: str | None, account: str | None) -> Category:
        session.require(owner=True)
        name = " ".join(name.split())
        if not name:
            raise AppError("A category needs a name.")
        if await self.repo.category_by_name(session.ledger_id, name):
            raise Conflict("A category with that name already exists.")
        existing = await self.repo.categories(session.ledger_id, include_archived=True)
        cat = Category(
            new_id(), session.ledger_id, name, account or _account_for(name), icon,
            max((c.sort_order for c in existing), default=-1) + 1,
        )  # fmt: skip
        await self.repo.insert_category(cat)
        await self.repo.audit(session.ledger_id, session.user.id, "category.created", cat.id, {"name": name}, self.clock.now())
        return cat

    async def update(self, session: Session, category_id: str, **changes: Any) -> Category:
        session.require(owner=True)
        cat = await self.repo.category(session.ledger_id, category_id)
        if cat is None:
            raise NotFound("No such category.")
        allowed = {k: v for k, v in changes.items() if v is not None and k in ("name", "icon", "hledger_account", "sort_order", "archived")}
        if "hledger_account" in allowed and not str(allowed["hledger_account"]).startswith("expenses:"):
            raise AppError("Category accounts must start with expenses:")
        updated = Category(**{**cat.__dict__, **allowed})
        await self.repo.update_category(updated)
        await self.repo.audit(session.ledger_id, session.user.id, "category.updated", cat.id, {k: str(v) for k, v in allowed.items()}, self.clock.now())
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

    async def ingest(
        self, gmail_id: str, raw: bytes, ledger_id: str | None = None, owner: OwnerProfile | None = None
    ) -> IngestResult:
        """Stores one mail in the ledger of the mailbox it came from, judged by that person's ``owner`` facts."""
        ledger = ledger_id or self.settings.ledger_id
        if await self.repo.raw_email_seen(ledger, gmail_id):
            return IngestResult("duplicate", duplicate=True)
        now = self.clock.now()
        result = parse_email(raw, fallback_id=f"<gmail-{gmail_id}>", require_dkim=self.settings.require_dkim)

        r2_key = None
        if self.blobs is not None and self.settings.keep_raw_mail and result.outcome != Outcome.SKIPPED:
            r2_key = f"raw/{ledger}/{gmail_id}.eml"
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
        c = classify(parsed, owner or self.settings.owner, self.settings.cash_mode)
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
    """Pulls new Jago mail from one Gmail account through its history, and keeps its watch alive.

    The mail goes into the ledger the account is linked to, which is its owner's own.
    """

    def __init__(
        self, repo: Repository, clock: Clock, settings: Settings, mail: MailSource, ingest: IngestService, email: str
    ):
        self.repo, self.clock, self.settings, self.mail, self.ingest = repo, clock, settings, mail, ingest
        self.email = email.lower()
        self.owner = profile_for(settings, self.email)

    async def sync(self, max_messages: int | None = None) -> dict[str, Any]:
        if max_messages is None:
            max_messages = self.settings.mails_per_run
        conn = await self.repo.gmail_account(self.email)
        if conn is None:
            return {"status": "not_connected"}
        ledger = conn["ledger_id"]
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
        pending = [i for i in ids if not await self.repo.raw_email_seen(ledger, i)]
        # Parse only a few mails per request to stay inside the free plan's CPU limit.
        # Mails already stored are skipped above, and the history id moves on only once
        # everything is in, so the next push or cron run picks up where this one stopped.
        for gmail_id in pending[:max_messages]:
            raw = await self.mail.raw_message(gmail_id)
            res = await self.ingest.ingest(gmail_id, raw, ledger, self.owner)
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
        return await self.repo.queue(session.ledger_id, since, limit)

    async def mark_written(self, session: Session, txn_id: str, skipped: bool = False) -> Transaction:
        session.require(owner=True)
        txn = await self.get(session, txn_id)
        if await self.repo.mark_written(session.ledger_id, txn.id, session.user.id, skipped, self.clock.now()):
            # Other phones clear their notification for it.
            await wake_phones(self.repo, self.notifier, session.ledger_id)
        updated = await self.repo.transaction(session.ledger_id, txn_id)
        assert updated is not None
        return updated

    async def inbox(self, session: Session) -> list[Transaction]:
        session.require()
        return await self.repo.transactions(session.ledger_id, inbox_only=True, limit=200)

    async def list(self, session: Session, month: str | None = None, limit: int = 200) -> list[Transaction]:
        session.require()
        start, end = month_range(month) if month else (None, None)
        return await self.repo.transactions(session.ledger_id, start, end, limit=limit)

    async def get(self, session: Session, txn_id: str) -> Transaction:
        session.require()
        txn = await self.repo.transaction(session.ledger_id, txn_id)
        if txn is None:
            raise NotFound("No such transaction.")
        return txn

    async def history(self, session: Session, txn_id: str) -> list[dict[str, Any]]:
        await self.get(session, txn_id)
        return await self.repo.audit_entries(session.ledger_id, txn_id)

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
            cat = await self.repo.category(session.ledger_id, category_id)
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
                await self.repo.upsert_rule(session.ledger_id, key, category_id, session.user.id, now)
        # The first pick wins (the version check above); the owner's phone writes it, others clear.
        await wake_phones(self.repo, self.notifier, session.ledger_id)
        updated = await self.repo.transaction(session.ledger_id, txn_id)
        assert updated is not None
        return updated


class ReportService:
    def __init__(self, repo: Repository, settings: Settings):
        self.repo, self.settings = repo, settings

    async def journal(self, session: Session, start: datetime | None = None, end: datetime | None = None) -> str:
        session.require()
        cats = await self.repo.categories(session.ledger_id, include_archived=True)
        txns = await self.repo.transactions(session.ledger_id, start, end, limit=100_000)
        return render_journal(txns, {c.id: c.hledger_account for c in cats})

    async def summary(self, session: Session, month: str) -> dict[str, Any]:
        session.require()
        start, end = month_range(month)
        cats = await self.repo.categories(session.ledger_id, include_archived=True)
        txns = await self.repo.transactions(session.ledger_id, start, end, limit=100_000)
        totals = monthly_summary(txns, {c.id: c.name for c in cats})
        uncategorized = sum(1 for t in txns if t.is_spending and not t.category_id and not t.fixed_account)
        return {"month": month, "total_idr": sum(totals.values()), "by_category": totals, "uncategorized_count": uncategorized}
