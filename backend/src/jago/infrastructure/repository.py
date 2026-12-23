"""SQL for every table. Runs unchanged on D1 and on sqlite3, through the ``Database`` port."""

from __future__ import annotations

import json
from datetime import datetime, timezone
from typing import Any

from ..application.ports import Database
from ..domain.models import Category, Direction, Member, Method, Role, Status, Transaction, User


def iso(dt: datetime | None) -> str | None:
    if dt is None:
        return None
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_iso(s: str | None) -> datetime | None:
    if not s:
        return None
    return datetime.fromisoformat(s.replace("Z", "+00:00"))


_TXN_COLUMNS = (
    "id, ledger_id, source_message_id, method, direction, amount_idr, occurred_at, status, is_internal, "
    "counterparty, counterparty_bank, account_last4, pocket, source_account, partner, fixed_account, category_id, "
    "categorized_by, categorized_at, note, version, written_at, updated_at"
)


def _txn(row: dict[str, Any]) -> Transaction:
    return Transaction(
        id=row["id"],
        ledger_id=row["ledger_id"],
        source_message_id=row["source_message_id"],
        method=Method(row["method"]),
        direction=Direction(row["direction"]),
        amount_idr=int(row["amount_idr"]),
        occurred_at=parse_iso(row["occurred_at"]),  # type: ignore[arg-type]
        status=Status(row["status"]),
        is_internal=bool(row["is_internal"]),
        counterparty=row["counterparty"],
        counterparty_bank=row["counterparty_bank"],
        account_last4=row["account_last4"],
        pocket=row["pocket"],
        source_account=row.get("source_account"),
        partner=row["partner"],
        fixed_account=row["fixed_account"],
        category_id=row["category_id"],
        categorized_by=row["categorized_by"],
        categorized_at=parse_iso(row["categorized_at"]),
        note=row["note"],
        version=int(row["version"]),
        written_at=parse_iso(row.get("written_at")),
        updated_at=parse_iso(row.get("updated_at")),
    )


def _category(row: dict[str, Any]) -> Category:
    return Category(
        id=row["id"],
        ledger_id=row["ledger_id"],
        name=row["name"],
        hledger_account=row["hledger_account"],
        icon=row["icon"],
        sort_order=int(row["sort_order"]),
        archived=bool(row["archived"]),
    )


class Repository:
    def __init__(self, db: Database):
        self.db = db

    # ------------------------------------------------------------------ users and members

    async def user_by_uid(self, firebase_uid: str) -> User | None:
        rows = await self.db.query(
            "SELECT id, firebase_uid, email, display_name FROM users WHERE firebase_uid = ?", (firebase_uid,)
        )
        return User(**rows[0]) if rows else None

    async def insert_user(self, user: User, now: datetime) -> None:
        await self.db.execute(
            "INSERT INTO users (id, firebase_uid, email, display_name, created_at) VALUES (?, ?, ?, ?, ?)",
            (user.id, user.firebase_uid, user.email, user.display_name, iso(now)),
        )

    async def ensure_ledger(self, ledger_id: str, name: str, now: datetime) -> bool:
        """Creates the ledger if missing; returns True when it was created."""
        changed = await self.db.execute(
            "INSERT OR IGNORE INTO ledgers (id, name, created_at) VALUES (?, ?, ?)", (ledger_id, name, iso(now))
        )
        return changed > 0

    async def membership(self, ledger_id: str, user_id: str) -> Member | None:
        rows = await self.db.query(
            "SELECT m.ledger_id, m.user_id, m.role, m.notify, u.display_name FROM ledger_members m "
            "JOIN users u ON u.id = m.user_id WHERE m.ledger_id = ? AND m.user_id = ?",
            (ledger_id, user_id),
        )
        return self._member(rows[0]) if rows else None

    async def memberships_of(self, user_id: str) -> list[Member]:
        rows = await self.db.query(
            "SELECT m.ledger_id, m.user_id, m.role, m.notify, u.display_name FROM ledger_members m "
            "JOIN users u ON u.id = m.user_id WHERE m.user_id = ?",
            (user_id,),
        )
        return [self._member(r) for r in rows]

    @staticmethod
    def _member(r: dict[str, Any]) -> Member:
        return Member(r["ledger_id"], r["user_id"], Role(r["role"]), r["display_name"], bool(r["notify"]))

    async def add_member(self, ledger_id: str, user_id: str, role: Role, now: datetime) -> None:
        await self.db.execute(
            "INSERT INTO ledger_members (ledger_id, user_id, role, notify, joined_at) VALUES (?, ?, ?, 1, ?) "
            "ON CONFLICT (ledger_id, user_id) DO UPDATE SET role = excluded.role",
            (ledger_id, user_id, role.value, iso(now)),
        )

    async def owner_user_id(self, ledger_id: str) -> str | None:
        rows = await self.db.query(
            "SELECT user_id FROM ledger_members WHERE ledger_id = ? AND role = 'owner' ORDER BY joined_at LIMIT 1",
            (ledger_id,),
        )
        return rows[0]["user_id"] if rows else None

    async def user(self, user_id: str) -> User | None:
        rows = await self.db.query("SELECT id, firebase_uid, email, display_name FROM users WHERE id = ?", (user_id,))
        return User(**rows[0]) if rows else None

    # ------------------------------------------------------------------ paired phones

    async def insert_device_token(self, token_hash: str, user_id: str, name: str | None, now: datetime) -> None:
        await self.db.execute(
            "INSERT INTO device_tokens (token_hash, user_id, name, created_at) VALUES (?, ?, ?, ?)",
            (token_hash, user_id, name, iso(now)),
        )

    async def device_user(self, token_hash: str) -> str | None:
        rows = await self.db.query(
            "SELECT user_id FROM device_tokens WHERE token_hash = ? AND revoked_at IS NULL", (token_hash,)
        )
        return rows[0]["user_id"] if rows else None

    async def revoke_device(self, token_hash: str, now: datetime) -> int:
        return await self.db.execute(
            "UPDATE device_tokens SET revoked_at = ?, push_endpoint = NULL WHERE token_hash = ? AND revoked_at IS NULL",
            (iso(now), token_hash),
        )

    async def revoke_user_devices(self, user_id: str, now: datetime) -> int:
        return await self.db.execute(
            "UPDATE device_tokens SET revoked_at = ?, push_endpoint = NULL WHERE user_id = ? AND revoked_at IS NULL",
            (iso(now), user_id),
        )

    async def set_push_endpoint(self, token_hash: str, endpoint: str | None) -> int:
        return await self.db.execute(
            "UPDATE device_tokens SET push_endpoint = ? WHERE token_hash = ? AND revoked_at IS NULL",
            (endpoint, token_hash),
        )

    async def push_endpoints(self, ledger_id: str) -> list[str]:
        """Endpoints of every paired phone of a member who gets notifications, and always the owner's."""
        rows = await self.db.query(
            "SELECT DISTINCT d.push_endpoint FROM device_tokens d JOIN ledger_members m ON m.user_id = d.user_id "
            "WHERE m.ledger_id = ? AND d.revoked_at IS NULL AND d.push_endpoint IS NOT NULL "
            "AND (m.role = 'owner' OR (m.notify = 1 AND m.role = 'editor'))",
            (ledger_id,),
        )
        return [r["push_endpoint"] for r in rows]

    async def drop_push_endpoints(self, endpoints: list[str]) -> None:
        if endpoints:
            await self.db.batch(
                [("UPDATE device_tokens SET push_endpoint = NULL WHERE push_endpoint = ?", (e,)) for e in endpoints]
            )

    async def devices_of(self, user_id: str) -> list[dict[str, Any]]:
        return await self.db.query(
            "SELECT token_hash, name, created_at FROM device_tokens WHERE user_id = ? AND revoked_at IS NULL "
            "ORDER BY created_at",
            (user_id,),
        )

    async def revoke_user_device(self, user_id: str, token_prefix: str, now: datetime) -> int:
        """Revokes one of the user's own phones, by the start of its token hash (as ``devices_of`` shows it)."""
        return await self.db.execute(
            "UPDATE device_tokens SET revoked_at = ?, push_endpoint = NULL "
            "WHERE user_id = ? AND substr(token_hash, 1, ?) = ? AND revoked_at IS NULL",
            (iso(now), user_id, len(token_prefix), token_prefix),
        )

    # ------------------------------------------------------------------ browser sign-in

    async def set_user_uid(self, user_id: str, uid: str, email: str) -> None:
        await self.db.execute("UPDATE users SET firebase_uid = ?, email = ? WHERE id = ?", (uid, email, user_id))

    async def set_user_email(self, user_id: str, email: str) -> None:
        await self.db.execute("UPDATE users SET email = ? WHERE id = ?", (email, user_id))

    async def owned_ledger(self, user_id: str) -> str | None:
        rows = await self.db.query(
            "SELECT ledger_id FROM ledger_members WHERE user_id = ? AND role = 'owner' ORDER BY joined_at LIMIT 1",
            (user_id,),
        )
        return rows[0]["ledger_id"] if rows else None

    async def insert_auth_request(
        self, state_hash: str, app_state: str, app_challenge: str, google_verifier: str, expires: datetime
    ) -> None:
        await self.db.execute(
            "INSERT INTO auth_requests (state_hash, app_state, app_challenge, google_verifier, expires_at) "
            "VALUES (?, ?, ?, ?, ?)",
            (state_hash, app_state, app_challenge, google_verifier, iso(expires)),
        )

    async def claim_auth_request(self, state_hash: str, now: datetime) -> dict[str, Any] | None:
        """Marks an unused, unexpired sign-in as used and returns it. Only one caller can win."""
        changed = await self.db.execute(
            "UPDATE auth_requests SET used_at = ? WHERE state_hash = ? AND used_at IS NULL AND expires_at > ?",
            (iso(now), state_hash, iso(now)),
        )
        if not changed:
            return None
        rows = await self.db.query(
            "SELECT app_state, app_challenge, google_verifier FROM auth_requests WHERE state_hash = ?", (state_hash,)
        )
        return rows[0] if rows else None

    async def insert_app_code(self, code_hash: str, user_id: str, app_challenge: str, expires: datetime) -> None:
        await self.db.execute(
            "INSERT INTO app_codes (code_hash, user_id, app_challenge, expires_at) VALUES (?, ?, ?, ?)",
            (code_hash, user_id, app_challenge, iso(expires)),
        )

    async def claim_app_code(self, code_hash: str, now: datetime) -> dict[str, Any] | None:
        """Uses up a code whatever happens next, so a wrong verifier can't be retried against it."""
        changed = await self.db.execute(
            "UPDATE app_codes SET used_at = ? WHERE code_hash = ? AND used_at IS NULL AND expires_at > ?",
            (iso(now), code_hash, iso(now)),
        )
        if not changed:
            return None
        rows = await self.db.query("SELECT user_id, app_challenge FROM app_codes WHERE code_hash = ?", (code_hash,))
        return rows[0] if rows else None

    async def purge_sign_ins(self, now: datetime) -> None:
        """Drops expired sign-in rows, so the two tables stay small."""
        await self.db.batch(
            [
                ("DELETE FROM auth_requests WHERE expires_at < ?", (iso(now),)),
                ("DELETE FROM app_codes WHERE expires_at < ?", (iso(now),)),
            ]
        )

    # ------------------------------------------------------------------ categories

    async def categories(self, ledger_id: str, include_archived: bool = False) -> list[Category]:
        sql = "SELECT * FROM categories WHERE ledger_id = ?"
        if not include_archived:
            sql += " AND archived = 0"
        rows = await self.db.query(sql + " ORDER BY sort_order, name", (ledger_id,))
        return [_category(r) for r in rows]

    async def category(self, ledger_id: str, category_id: str) -> Category | None:
        rows = await self.db.query("SELECT * FROM categories WHERE ledger_id = ? AND id = ?", (ledger_id, category_id))
        return _category(rows[0]) if rows else None

    async def category_by_name(self, ledger_id: str, name: str) -> Category | None:
        rows = await self.db.query(
            "SELECT * FROM categories WHERE ledger_id = ? AND lower(name) = lower(?)", (ledger_id, name)
        )
        return _category(rows[0]) if rows else None

    async def insert_category(self, c: Category) -> None:
        await self.db.execute(
            "INSERT INTO categories (id, ledger_id, name, hledger_account, icon, sort_order, archived) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            (c.id, c.ledger_id, c.name, c.hledger_account, c.icon, c.sort_order, int(c.archived)),
        )

    async def update_category(self, c: Category) -> None:
        await self.db.execute(
            "UPDATE categories SET name = ?, hledger_account = ?, icon = ?, sort_order = ?, archived = ? "
            "WHERE ledger_id = ? AND id = ?",
            (c.name, c.hledger_account, c.icon, c.sort_order, int(c.archived), c.ledger_id, c.id),
        )

    # ------------------------------------------------------------------ mail and transactions

    async def raw_email_seen(self, ledger_id: str, gmail_id: str) -> bool:
        rows = await self.db.query(
            "SELECT 1 AS x FROM raw_emails WHERE ledger_id = ? AND gmail_id = ?", (ledger_id, gmail_id)
        )
        return bool(rows)

    async def insert_raw_email(
        self,
        gmail_id: str,
        message_id: str,
        ledger_id: str,
        outcome: str,
        reason: str | None,
        parser_version: str,
        r2_key: str | None,
        now: datetime,
    ) -> bool:
        """Returns False when the same mail (by Gmail id or Message-Id) was already stored."""
        changed = await self.db.execute(
            "INSERT OR IGNORE INTO raw_emails (gmail_id, message_id, ledger_id, outcome, reason, parser_version, "
            "r2_key, received_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (gmail_id, message_id, ledger_id, outcome, reason, parser_version, r2_key, iso(now)),
        )
        return changed > 0

    async def insert_transaction(self, t: Transaction, now: datetime) -> bool:
        changed = await self.db.execute(
            f"INSERT OR IGNORE INTO transactions ({_TXN_COLUMNS}, created_at) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (
                t.id, t.ledger_id, t.source_message_id, t.method.value, t.direction.value, t.amount_idr,
                iso(t.occurred_at), t.status.value, int(t.is_internal), t.counterparty, t.counterparty_bank,
                t.account_last4, t.pocket, t.source_account, t.partner, t.fixed_account, t.category_id, t.categorized_by,
                iso(t.categorized_at), t.note, t.version, iso(t.written_at), iso(now), iso(now),
            ),
        )  # fmt: skip
        return changed > 0

    async def transaction(self, ledger_id: str, txn_id: str) -> Transaction | None:
        rows = await self.db.query(
            f"SELECT {_TXN_COLUMNS} FROM transactions WHERE ledger_id = ? AND id = ?", (ledger_id, txn_id)
        )
        return _txn(rows[0]) if rows else None

    async def transactions(
        self,
        ledger_id: str,
        start: datetime | None = None,
        end: datetime | None = None,
        inbox_only: bool = False,
        limit: int = 500,
    ) -> list[Transaction]:
        sql = f"SELECT {_TXN_COLUMNS} FROM transactions WHERE ledger_id = ?"
        params: list[Any] = [ledger_id]
        if start:
            sql += " AND occurred_at >= ?"
            params.append(iso(start))
        if end:
            sql += " AND occurred_at < ?"
            params.append(iso(end))
        if inbox_only:
            sql += (
                " AND category_id IS NULL AND fixed_account IS NULL AND is_internal = 0"
                " AND direction = 'out' AND status != 'ignored' AND written_at IS NULL"
            )
        sql += " ORDER BY occurred_at DESC, id LIMIT ?"
        params.append(limit)
        return [_txn(r) for r in await self.db.query(sql, tuple(params))]

    async def update_transaction_category(
        self,
        t: Transaction,
        expected_version: int,
        category_id: str | None,
        status: Status,
        note: str | None,
        actor: str,
        now: datetime,
        audit_action: str,
        audit_detail: dict[str, Any],
    ) -> bool:
        """Optimistic update: succeeds only if nobody changed the row since ``expected_version``."""
        changed = await self.db.execute(
            "UPDATE transactions SET category_id = ?, status = ?, note = ?, categorized_by = ?, categorized_at = ?, "
            "version = version + 1, updated_at = ? WHERE ledger_id = ? AND id = ? AND version = ? AND written_at IS NULL",
            (category_id, status.value, note, actor, iso(now), iso(now), t.ledger_id, t.id, expected_version),
        )
        if changed:
            await self.audit(t.ledger_id, actor, audit_action, t.id, audit_detail, now)
        return changed > 0

    async def queue(self, ledger_id: str, since: datetime | None, limit: int = 200) -> list[Transaction]:
        """What the owner's phone still has to write.

        Without ``since``: every transaction not yet written and not ignored, oldest first.
        With ``since``: everything changed in or after that second, written and ignored ones
        included, so a phone can clear what another phone handled meanwhile. Times are stored to
        the second, so the same second is read again rather than missed; the phone de-duplicates.
        """
        if since is None:
            sql = (
                f"SELECT {_TXN_COLUMNS} FROM transactions WHERE ledger_id = ? AND written_at IS NULL "
                "AND status != 'ignored' ORDER BY occurred_at, id LIMIT ?"
            )
            params: tuple = (ledger_id, limit)
        else:
            sql = (
                f"SELECT {_TXN_COLUMNS} FROM transactions WHERE ledger_id = ? AND updated_at >= ? "
                "ORDER BY updated_at, id LIMIT ?"
            )
            params = (ledger_id, iso(since), limit)
        return [_txn(r) for r in await self.db.query(sql, params)]

    async def mark_written(self, ledger_id: str, txn_id: str, actor: str, skipped: bool, now: datetime) -> bool:
        """Marks a transaction as in the journal. Idempotent: a second call changes nothing and returns False."""
        changed = await self.db.execute(
            "UPDATE transactions SET written_at = ?, updated_at = ?, version = version + 1 "
            "WHERE ledger_id = ? AND id = ? AND written_at IS NULL",
            (iso(now), iso(now), ledger_id, txn_id),
        )
        if changed:
            await self.audit(ledger_id, actor, "txn.skipped" if skipped else "txn.written", txn_id, {}, now)
        return changed > 0

    # ------------------------------------------------------------------ rules

    async def rule_for(self, ledger_id: str, merchant_key: str) -> str | None:
        rows = await self.db.query(
            "SELECT r.category_id FROM category_rules r JOIN categories c ON c.id = r.category_id "
            "WHERE r.ledger_id = ? AND r.merchant_key = ? AND c.archived = 0",
            (ledger_id, merchant_key),
        )
        return rows[0]["category_id"] if rows else None

    async def upsert_rule(self, ledger_id: str, merchant_key: str, category_id: str, actor: str, now: datetime) -> None:
        await self.db.execute(
            "INSERT INTO category_rules (ledger_id, merchant_key, category_id, created_by, updated_at) "
            "VALUES (?, ?, ?, ?, ?) ON CONFLICT (ledger_id, merchant_key) DO UPDATE SET "
            "category_id = excluded.category_id, created_by = excluded.created_by, updated_at = excluded.updated_at",
            (ledger_id, merchant_key, category_id, actor, iso(now)),
        )

    # ------------------------------------------------------------------ audit and Gmail state

    async def audit(
        self, ledger_id: str, actor: str, action: str, entity_id: str | None, detail: dict[str, Any], now: datetime
    ) -> None:
        await self.db.execute(
            "INSERT INTO audit_log (ledger_id, actor, action, entity_id, detail, at) VALUES (?, ?, ?, ?, ?, ?)",
            (ledger_id, actor, action, entity_id, json.dumps(detail, separators=(",", ":")), iso(now)),
        )

    async def audit_entries(self, ledger_id: str, entity_id: str) -> list[dict[str, Any]]:
        return await self.db.query(
            "SELECT actor, action, detail, at FROM audit_log WHERE ledger_id = ? AND entity_id = ? ORDER BY id",
            (ledger_id, entity_id),
        )

    async def gmail_accounts(self, ledger_id: str | None = None) -> list[dict[str, Any]]:
        """The mailboxes of one ledger, or of every ledger."""
        if ledger_id is None:
            return await self.db.query("SELECT * FROM gmail_accounts ORDER BY email")
        return await self.db.query("SELECT * FROM gmail_accounts WHERE ledger_id = ? ORDER BY email", (ledger_id,))

    async def gmail_account(self, email: str) -> dict[str, Any] | None:
        rows = await self.db.query("SELECT * FROM gmail_accounts WHERE email = ?", (email.lower(),))
        return rows[0] if rows else None

    async def save_gmail_account(self, ledger_id: str, email: str, label_id: str, now: datetime) -> None:
        """Connects a mailbox to a ledger, or moves it there.

        Its history id is kept, so no mail is read twice and a moved mailbox starts from now.
        """
        await self.db.execute(
            "INSERT INTO gmail_accounts (ledger_id, email, label_id, connected_at) VALUES (?, ?, ?, ?) "
            "ON CONFLICT (email) DO UPDATE SET ledger_id = excluded.ledger_id, label_id = excluded.label_id, "
            "connected_at = excluded.connected_at, last_error = NULL",
            (ledger_id, email.lower(), label_id, iso(now)),
        )

    async def remove_gmail_account(self, email: str) -> bool:
        return await self.db.execute("DELETE FROM gmail_accounts WHERE email = ?", (email.lower(),)) > 0

    async def update_sync_state(
        self,
        ledger_id: str,
        email: str,
        history_id: str | None,
        now: datetime,
        error: str | None = None,
        watch_expires_at: datetime | None = None,
    ) -> None:
        await self.db.execute(
            "UPDATE gmail_accounts SET history_id = COALESCE(?, history_id), last_sync_at = ?, last_error = ?, "
            "watch_expires_at = COALESCE(?, watch_expires_at) WHERE ledger_id = ? AND email = ?",
            (history_id, iso(now), error, iso(watch_expires_at), ledger_id, email.lower()),
        )
