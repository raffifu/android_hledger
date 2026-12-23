import asyncio
from datetime import datetime, timedelta, timezone

import pytest
from conftest import fixture

from jago.application.services import (
    AppError,
    CategoryService,
    Conflict,
    Forbidden,
    IngestService,
    MemberService,
    NotFound,
    ReportService,
    Settings,
    SyncService,
    TransactionService,
)
from jago.domain.models import OwnerProfile, Role
from jago.infrastructure.local import FixedClock, MemoryBlobs, SqliteDatabase
from jago.infrastructure.repository import Repository

NOW = datetime(2026, 12, 12, 3, 0, tzinfo=timezone.utc)



class FakeNotifier:
    def __init__(self):
        self.sent = []

    async def wake(self, endpoints):
        self.sent.append(list(endpoints))
        return [e for e in endpoints if "dead" in e]


class FakeMail:
    def __init__(self, messages, history=None):
        self.messages = messages  # gmail id -> raw
        self.history = history
        self.watched = 0

    async def changed_message_ids(self, start):
        return self.history

    async def recent_message_ids(self, days):
        return list(self.messages)

    async def raw_message(self, mid):
        return self.messages[mid]

    async def watch(self):
        self.watched += 1
        return "100", NOW + timedelta(days=7)


@pytest.fixture
def app():
    db = SqliteDatabase()
    repo = Repository(db)
    clock = FixedClock(NOW)
    settings = Settings(owner_emails=["owner@example.com"], owner=OwnerProfile(names=["Budi Santoso"]))
    notifier = FakeNotifier()
    blobs = MemoryBlobs()
    return dict(
        repo=repo,
        clock=clock,
        settings=settings,
        notifier=notifier,
        blobs=blobs,
        members=MemberService(repo, clock, settings),
        cats=CategoryService(repo, clock, settings),
        ingest=IngestService(repo, clock, settings, blobs, notifier),
        txns=TransactionService(repo, clock, settings, notifier),
        reports=ReportService(repo, settings),
    )


async def pair(app, code, name, endpoint=None):
    token, session = await app["members"].pair(code, name)
    if endpoint:
        await app["members"].set_push_endpoint(session, endpoint)
    return token, session


async def owner_session(app, endpoint="https://ntfy.sh/up-owner"):
    code, _ = await app["members"].create_pairing_code()
    _, s = await pair(app, code, "Owner phone", endpoint)
    return s


def test_owner_pairing_and_invites(app):
    async def go():
        owner = await owner_session(app)
        assert owner.member.role is Role.OWNER
        cats = await app["cats"].list(owner)
        assert [c.name for c in cats][:3] == ["Food", "Transportation", "Charity"]

        # a second owner phone joins the same owner, not a new one
        code, _ = await app["members"].create_pairing_code()
        _, second = await pair(app, code.lower(), "Tablet")
        assert second.user.id == owner.user.id
        with pytest.raises(NotFound):
            await app["members"].pair(code, "again")  # single use

        invite, _ = await app["members"].create_invite(owner, Role.EDITOR)
        token, kid = await pair(app, invite.lower(), "Kid's phone")
        assert kid.member.role is Role.EDITOR and kid.user.id != owner.user.id
        with pytest.raises(NotFound):
            await app["members"].pair(invite, "someone else")  # single use
        with pytest.raises(Forbidden):
            await app["members"].create_invite(kid, Role.VIEWER)
        with pytest.raises(Forbidden):
            await app["txns"].queue(kid, None)  # only the owner's phone writes the journal

        # tokens: valid until revoked; removing a member revokes every phone of theirs
        assert (await app["members"].session_for_token(token)).user.id == kid.user.id
        assert await app["members"].session_for_token("not-a-token") is None
        await app["members"].remove_member(owner, kid.user.id)
        assert await app["members"].session_for_token(token) is None

    asyncio.run(go())


def test_invite_expires_after_48_hours(app):
    async def go():
        owner = await owner_session(app)
        invite, expires = await app["members"].create_invite(owner, Role.VIEWER)
        assert expires - NOW == timedelta(hours=48)
        app["clock"].current = NOW + timedelta(hours=49)
        with pytest.raises(NotFound):
            await app["members"].pair(invite, "late")

    asyncio.run(go())


def test_push_endpoints_must_be_on_an_allowed_server(app):
    async def go():
        owner = await owner_session(app)
        for bad in ["http://ntfy.sh/up1", "https://evil.example/up1", "https://user:pw@ntfy.sh/x", "https://ntfy.sh:8443/x",
                    "https://ntfy.sh.evil.example/x"]:
            with pytest.raises(AppError):
                await app["members"].set_push_endpoint(owner, bad)
        await app["members"].set_push_endpoint(owner, "https://ntfy.sh/upAbC123?up=1")
        assert await app["repo"].push_endpoints("main") == ["https://ntfy.sh/upAbC123?up=1"]
        await app["members"].unpair(owner)
        assert await app["repo"].push_endpoints("main") == []

    asyncio.run(go())


def test_ingest_wakes_phones_categorize_and_rules(app):
    async def go():
        owner = await owner_session(app)
        code, _ = await app["members"].create_pairing_code()
        await pair(app, code, "old phone", "https://ntfy.sh/up-dead")
        r = await app["ingest"].ingest("g1", fixture("qris"))
        assert r.outcome == "transaction" and r.notified == 1
        assert set(app["notifier"].sent[0]) == {"https://ntfy.sh/up-owner", "https://ntfy.sh/up-dead"}
        # the gone endpoint is dropped
        assert await app["repo"].push_endpoints("main") == ["https://ntfy.sh/up-owner"]
        assert "raw/g1.eml" in app["blobs"].data
        # duplicate by Gmail id
        assert (await app["ingest"].ingest("g1", fixture("qris"))).duplicate

        inbox = await app["txns"].inbox(owner)
        assert [t.id for t in inbox] == [r.transaction_id]
        food = next(c for c in await app["cats"].list(owner) if c.name == "Food")
        t = await app["txns"].categorize(owner, r.transaction_id, food.id, expected_version=1, note="lunch")
        assert t.category_id == food.id and t.version == 2 and t.note == "lunch"
        with pytest.raises(Conflict):
            await app["txns"].categorize(owner, r.transaction_id, food.id, expected_version=1)
        assert await app["txns"].inbox(owner) == []
        history = await app["txns"].history(owner, r.transaction_id)
        assert [h["action"] for h in history] == ["txn.created", "txn.categorized"]

    asyncio.run(go())


def test_rule_applies_to_next_mail_from_same_merchant(app):
    async def go():
        owner = await owner_session(app)
        r1 = await app["ingest"].ingest("g1", fixture("qris"))
        food = next(c for c in await app["cats"].list(owner) if c.name == "Food")
        await app["txns"].categorize(owner, r1.transaction_id, food.id, 1)
        raw2 = fixture("qris").replace(b"qris-0001", b"qris-0002")
        app["notifier"].sent.clear()
        r2 = await app["ingest"].ingest("g2", raw2)
        t2 = await app["txns"].get(owner, r2.transaction_id)
        assert t2.category_id == food.id and t2.categorized_by == "rule"
        # still a wake-up: the owner's phone writes rule-sorted spends too
        assert len(app["notifier"].sent) == 1

    asyncio.run(go())


def test_internal_moves_are_not_spending(app):
    async def go():
        owner = await owner_session(app)
        for i, name in enumerate(["transfer_own", "topup", "incoming_ewallet", "cashout", "fee", "sadaqah", "incoming_transfer"]):
            await app["ingest"].ingest(f"g{i}", fixture(name))
        assert await app["txns"].inbox(owner) == []
        queue = await app["txns"].queue(owner, None)
        # none waits for a pick: each has a fixed account or a category set by the system (Sadaqah is Charity)
        assert len(queue) == 7 and all(t.fixed_account or t.category_id for t in queue)
        summary = await app["reports"].summary(owner, "2026-11")
        assert summary["by_category"] == {"Charity": 50000}
        journal = await app["reports"].journal(owner)
        assert "Assets:Cash  300000 IDR" in journal
        assert "Expenses:Fees  5000 IDR" in journal

    asyncio.run(go())


def test_viewer_cannot_categorize(app):
    async def go():
        owner = await owner_session(app)
        code, _ = await app["members"].create_invite(owner, Role.VIEWER)
        _, viewer = await pair(app, code, "Viewer", "https://ntfy.sh/up-viewer")
        r = await app["ingest"].ingest("g1", fixture("qris"))
        with pytest.raises(Forbidden):
            await app["txns"].categorize(viewer, r.transaction_id, None, 1, ignore=True)
        # viewers get no wake-ups
        assert await app["repo"].push_endpoints("main") == ["https://ntfy.sh/up-owner"]

    asyncio.run(go())


def test_rejected_and_review_mails_are_recorded(app):
    async def go():
        await owner_session(app)
        assert (await app["ingest"].ingest("s1", fixture("spoofed_sender"))).outcome == "rejected"
        assert (await app["ingest"].ingest("s2", fixture("unknown_with_amount"))).outcome == "needs_review"
        assert (await app["ingest"].ingest("s3", fixture("contact_added"))).outcome == "skipped"
        assert "raw/s3.eml" not in app["blobs"].data

    asyncio.run(go())


def test_sync_uses_history_and_renews_watch(app):
    async def go():
        await owner_session(app)
        await app["repo"].save_gmail_account("main", "owner@example.com", "Label_1", NOW)
        mail = FakeMail({"a": fixture("qris"), "b": fixture("card")}, history=None)
        sync = SyncService(app["repo"], app["clock"], app["settings"], mail, app["ingest"], "owner@example.com")
        out = await sync.sync(max_messages=5)
        assert mail.watched == 1 and out["processed"] == {"transaction": 2}
        conn = await app["repo"].gmail_account("main", "owner@example.com")
        assert conn["history_id"] == "100"
        mail.history = (["a", "c"], "120")
        mail.messages["c"] = fixture("topup")
        out = await sync.sync(max_messages=5)
        assert mail.watched == 1  # watch still valid for days
        assert out["processed"] == {"transaction": 1}
        assert (await app["repo"].gmail_account("main", "owner@example.com"))["history_id"] == "120"

    asyncio.run(go())


def test_sync_parses_one_mail_per_request_and_resumes(app):
    """The free plan stops a request after 10 ms of CPU, so each request parses one mail."""

    async def go():
        await owner_session(app)
        await app["repo"].save_gmail_account("main", "owner@example.com", "Label_1", NOW)
        mail = FakeMail({"a": fixture("qris"), "b": fixture("card")}, history=None)
        sync = SyncService(app["repo"], app["clock"], app["settings"], mail, app["ingest"], "owner@example.com")
        await sync.sync(max_messages=5)  # sets the starting history id
        mail.history = (["a", "b", "c", "d"], "130")
        mail.messages["c"] = fixture("topup")
        mail.messages["d"] = fixture("sadaqah")
        first = await sync.sync()
        assert first["left"] == 1 and sum(first["processed"].values()) == 1
        assert (await app["repo"].gmail_account("main", "owner@example.com"))["history_id"] == "100"  # not finished yet
        second = await sync.sync()
        assert second["left"] == 0 and sum(second["processed"].values()) == 1
        assert (await app["repo"].gmail_account("main", "owner@example.com"))["history_id"] == "130"

    asyncio.run(go())


def test_queue_since_and_written(app):
    """The owner's phone pulls the queue, writes entries, and marks them written; family picks show up as changes."""

    async def go():
        owner = await owner_session(app)
        invite, _ = await app["members"].create_invite(owner, Role.EDITOR)
        _, kid = await pair(app, invite, "Kid", "https://ntfy.sh/up-kid")
        r1 = await app["ingest"].ingest("g1", fixture("qris"))
        r2 = await app["ingest"].ingest("g2", fixture("fee"))
        queue = await app["txns"].queue(owner, None)
        assert {t.id for t in queue} == {r1.transaction_id, r2.transaction_id}
        assert all(t.updated_at == NOW for t in queue)

        # the kid picks a category a minute later; the owner's phone sees it in the changes since then
        app["clock"].current = NOW + timedelta(minutes=1)
        app["notifier"].sent.clear()
        food = next(c for c in await app["cats"].list(kid) if c.name == "Food")
        await app["txns"].categorize(kid, r1.transaction_id, food.id, 1)
        assert app["notifier"].sent and "https://ntfy.sh/up-owner" in app["notifier"].sent[0]
        changed = await app["txns"].queue(owner, NOW + timedelta(seconds=30))
        assert [t.id for t in changed] == [r1.transaction_id] and changed[0].category_id == food.id

        # written: idempotent, out of the queue and the family inbox, and no more picks on it
        t = await app["txns"].mark_written(owner, r1.transaction_id)
        assert t.written_at is not None
        again = await app["txns"].mark_written(owner, r1.transaction_id)
        assert again.written_at == t.written_at
        with pytest.raises(Conflict):
            await app["txns"].categorize(kid, r1.transaction_id, food.id, t.version)
        assert [x.id for x in await app["txns"].queue(owner, None)] == [r2.transaction_id]
        assert await app["txns"].inbox(kid) == []
        # a phone that asks for changes still learns it was written, so it can clear its notification
        changed = await app["txns"].queue(owner, NOW + timedelta(seconds=30))
        assert any(x.id == r1.transaction_id and x.written_at for x in changed)
        with pytest.raises(Forbidden):
            await app["txns"].mark_written(kid, r2.transaction_id)
        history = await app["txns"].history(owner, r1.transaction_id)
        assert [h["action"] for h in history] == ["txn.created", "txn.categorized", "txn.written"]

    asyncio.run(go())


def test_migration_moves_the_old_connection():
    """0003 turns the one-account table into one row per account."""
    import sqlite3
    from pathlib import Path

    migrations = sorted((Path(__file__).parents[1] / "migrations").glob("*.sql"))
    conn = sqlite3.connect(":memory:")
    for f in migrations[:2]:
        conn.executescript(f.read_text())
    conn.execute("INSERT INTO ledgers (id, name, created_at) VALUES ('main', 'Main', '2026-12-01T00:00:00Z')")
    conn.execute(
        "INSERT INTO gmail_connection (ledger_id, email, label_id, history_id) VALUES ('main', 'Owner@Example.com', 'L1', '42')"
    )
    conn.executescript(migrations[2].read_text())
    rows = conn.execute("SELECT ledger_id, email, label_id, history_id FROM gmail_accounts").fetchall()
    assert rows == [("main", "owner@example.com", "L1", "42")]
    assert not conn.execute("SELECT name FROM sqlite_master WHERE name = 'gmail_connection'").fetchall()


def test_ingest_stores_the_source_pocket(app):
    async def go():
        owner = await owner_session(app)
        r = await app["ingest"].ingest("g1", fixture("qris"))
        t = await app["repo"].transaction(app["settings"].ledger_id, r.transaction_id)
        assert (t.source_account, t.pocket) == ("100000001234", None)  # stored as read; naming is the app's job
        r = await app["ingest"].ingest("g2", fixture("qris_named"))
        t = await app["repo"].transaction(app["settings"].ledger_id, r.transaction_id)
        assert (t.source_account, t.pocket) == ("100000005678", "SDC")
        queued = {x.id: x.source_account for x in await app["txns"].queue(owner, None)}
        assert set(queued.values()) == {"100000001234", "100000005678"}

    asyncio.run(go())


def test_migration_adds_source_account():
    """0004 adds an empty source_account to rows that are already there."""
    import sqlite3
    from pathlib import Path

    migrations = sorted((Path(__file__).parents[1] / "migrations").glob("*.sql"))
    conn = sqlite3.connect(":memory:")
    for f in migrations[:3]:
        conn.executescript(f.read_text())
    conn.execute("INSERT INTO ledgers (id, name, created_at) VALUES ('main', 'Main', '2026-12-01T00:00:00Z')")
    conn.execute(
        "INSERT INTO transactions (id, ledger_id, source_message_id, method, direction, amount_idr, occurred_at, created_at)"
        " VALUES ('t1', 'main', '<m1>', 'qris', 'out', 1000, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')"
    )
    conn.executescript(migrations[3].read_text())
    assert conn.execute("SELECT id, source_account FROM transactions").fetchall() == [("t1", None)]
