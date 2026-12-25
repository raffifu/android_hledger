"""Builds the services from Worker bindings and settings. One container per isolate."""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from typing import Any

from ..application.ports import BlobStore, Clock, Crypto, Database, Http, KeyValue
from ..application.services import (
    AuthService,
    CategoryService,
    IngestService,
    ReportService,
    Settings,
    SyncService,
    TransactionService,
)
from ..domain.classify import CashMode
from ..domain.models import OwnerProfile
from .google import GmailClient, GoogleError, GoogleOAuth
from .jwt import JwksCache, TokenVerifier
from .push import UnifiedPushNotifier
from .repository import Repository

log = logging.getLogger("jago.sync")


@dataclass
class Config:
    """Plain values from Worker vars and secrets (see wrangler.toml and the README)."""

    # The Google accounts that can sign in (ALLOWED_EMAILS, or OWNER_EMAILS from before sign-in).
    allowed_emails: list[str]
    # Plain entries count for everyone; "email=VALUE" entries only for that person's own ledger.
    owner_names: list[str]
    owner_account_last4: list[str]
    cash_mode: CashMode
    public_url: str
    mails_per_run: int = 1
    google_client_id: str = ""
    google_client_secret: str = ""
    gmail_label: str = "Jago"
    pubsub_topic: str = ""
    pubsub_audience: str = ""
    pubsub_service_account: str = ""
    admin_token: str = ""
    # Push servers a phone's UnifiedPush endpoint may be on. ntfy's public server by default.
    push_hosts: list[str] = field(default_factory=lambda: ["ntfy.sh"])

    @staticmethod
    def from_env(get) -> "Config":
        """``get(name)`` returns a var or secret as a string, or None."""

        def lst(name: str) -> list[str]:
            return [x.strip() for x in (get(name) or "").split(",") if x.strip()]

        public = (get("PUBLIC_URL") or "").rstrip("/")
        return Config(
            allowed_emails=lst("ALLOWED_EMAILS") or lst("OWNER_EMAILS"),
            owner_names=lst("OWNER_NAMES"),
            owner_account_last4=lst("OWNER_ACCOUNT_LAST4"),
            cash_mode=CashMode(get("CASH_MODE") or "asset"),
            mails_per_run=int(get("MAILS_PER_RUN") or "1"),
            public_url=public,
            google_client_id=get("GOOGLE_CLIENT_ID") or "",
            google_client_secret=get("GOOGLE_CLIENT_SECRET") or "",
            gmail_label=get("GMAIL_LABEL") or "Jago",
            pubsub_topic=get("PUBSUB_TOPIC") or "",
            pubsub_audience=get("PUBSUB_AUDIENCE") or (public + "/pubsub/push"),
            pubsub_service_account=get("PUBSUB_SERVICE_ACCOUNT") or "",
            admin_token=get("ADMIN_TOKEN") or "",
            push_hosts=lst("PUSH_HOSTS") or ["ntfy.sh"],
        )


def split_per_person(entries: list[str]) -> tuple[list[str], dict[str, list[str]]]:
    """``["BUDI", "siti@example.com=SITI AMINAH"]`` → (["BUDI"], {"siti@example.com": ["SITI AMINAH"]})."""
    shared: list[str] = []
    own: dict[str, list[str]] = {}
    for entry in entries:
        email, sep, value = entry.partition("=")
        if sep and "@" in email and value.strip():
            own.setdefault(email.strip().lower(), []).append(value.strip())
        else:
            shared.append(entry)
    return shared, own


class Container:
    def __init__(
        self,
        config: Config,
        db: Database,
        kv: KeyValue,
        blobs: BlobStore | None,
        http: Http,
        crypto: Crypto,
        clock: Clock,
    ):
        self.config, self.kv, self.http, self.crypto, self.clock = config, kv, http, crypto, clock
        names, names_by_email = split_per_person(config.owner_names)
        last4, last4_by_email = split_per_person(config.owner_account_last4)
        self.settings = Settings(
            allowed_emails=[e.lower() for e in config.allowed_emails],
            owner=OwnerProfile(names=names, own_account_last4=last4),
            owners_by_email={
                e: OwnerProfile(names=names_by_email.get(e, []), own_account_last4=last4_by_email.get(e, []))
                for e in set(names_by_email) | set(last4_by_email)
            },
            cash_mode=config.cash_mode,
            mails_per_run=config.mails_per_run,
        )
        self.repo = Repository(db)
        self.verifier = TokenVerifier(crypto, JwksCache(http, kv, clock), clock)
        self.oauth = GoogleOAuth(
            http, kv, config.google_client_id, config.google_client_secret, config.public_url + "/auth/google/callback"
        )
        notifier = UnifiedPushNotifier(http, config.push_hosts)
        self.auth = AuthService(self.repo, clock, self.settings, config.push_hosts)
        self.categories = CategoryService(self.repo, clock, self.settings)
        self.ingest = IngestService(self.repo, clock, self.settings, blobs, notifier)
        self.transactions = TransactionService(self.repo, clock, self.settings, notifier)
        self.reports = ReportService(self.repo, self.settings)

    def sync_service_for(self, account: dict) -> SyncService:
        email = account["email"]
        gmail = GmailClient(self.http, self.oauth.account(email), account["label_id"], self.config.pubsub_topic)
        return SyncService(self.repo, self.clock, self.settings, gmail, self.ingest, email)

    async def sync_services(self, email: str | None = None) -> list[SyncService]:
        """One per connected Gmail account in every ledger, or only ``email``'s when it is connected."""
        accounts = await self.repo.gmail_accounts()
        if email:
            accounts = [a for a in accounts if a["email"] == email.lower()]
        return [self.sync_service_for(a) for a in accounts]

    async def sync(self, email: str | None = None) -> dict[str, Any]:
        """Syncs the connected Gmail accounts (or one), sharing one request's mail budget between them."""
        services = await self.sync_services(email)
        if not services:
            return {"status": "not_connected"}
        budget = self.settings.mails_per_run
        accounts: dict[str, Any] = {}
        for sync in services:
            try:
                # Even with no budget left, a sync renews the account's watch and lists what's waiting.
                result = await sync.sync(max_messages=budget)
                budget = max(0, budget - sum(result.get("processed", {}).values()))
            except GoogleError as e:
                log.error("sync of %s failed: %s", sync.email, e)
                account = await self.repo.gmail_account(sync.email)
                if account:
                    await self.repo.update_sync_state(account["ledger_id"], sync.email, None, self.clock.now(), str(e))
                result = {"status": "error", "error": str(e)}
            accounts[sync.email] = result
        ok = all(r.get("status") == "ok" for r in accounts.values())
        return {"status": "ok" if ok else "error", "accounts": accounts}

