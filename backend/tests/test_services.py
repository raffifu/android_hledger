import asyncio
from datetime import datetime, timedelta, timezone

import pytest
from conftest import fixture

from jago.application.services import (
    AppError,
    AuthService,
    CategoryService,
    Conflict,
    Forbidden,
    IngestService,
    NotFound,
    ReportService,
    Settings,
    SyncService,
    TransactionService,
    pkce_challenge,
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
    settings = Settings(allowed_emails=["owner@example.com", "partner@example.com"], owner=OwnerProfile(names=["Budi Santoso"]))
    notifier = FakeNotifier()
    blobs = MemoryBlobs()
    return dict(
        repo=repo,
        clock=clock,
        settings=settings,
        notifier=notifier,
        blobs=blobs,
        auth=AuthService(repo, clock, settings),
        cats=CategoryService(repo, clock, settings),
        ingest=IngestService(repo, clock, settings, blobs, notifier),
        txns=TransactionService(repo, clock, settings, notifier),
        reports=ReportService(repo, settings),
    )


VERIFIER = "v" * 43


async def sign_in(app, email="owner@example.com", name="Owner phone", endpoint=None):
    """What the browser round trip ends in: a verified Google account, a one-time code, the app's verifier."""
    user, _ = await app["auth"].sign_in("sub-" + email.split("@")[0], email)
    code = await app["auth"].issue_app_code(user.id, pkce_challenge(VERIFIER))
    token, session = await app["auth"].redeem(code, VERIFIER, name)
    if endpoint:
        await app["auth"].set_push_endpoint(session, endpoint)
    return token, session


async def owner_session(app, endpoint="https://ntfy.sh/up-owner"):
    _, s = await sign_in(app, endpoint=endpoint)
    return s


def test_sign_in_gives_each_person_their_own_ledger(app):
    async def go():
        token, owner = await sign_in(app, endpoint="https://ntfy.sh/up-owner")
        assert owner.member.role is Role.OWNER and owner.ledger_id == "main"  # first person on a new install
        cats = await app["cats"].list(owner)
        assert [c.name for c in cats][:3] == ["Food", "Transportation", "Charity"]

        # signing in again (a second phone) finds the same person and ledger
        _, tablet = await sign_in(app, name="Tablet")
        assert tablet.user.id == owner.user.id and tablet.ledger_id == "main"

        # the second person gets a ledger of their own, with its own categories
        partner_token, partner = await sign_in(app, "partner@example.com", "Partner phone", "https://ntfy.sh/up-partner")
        assert partner.user.id != owner.user.id and partner.ledger_id != "main"
        assert {c.ledger_id for c in await app["cats"].list(partner)} == {partner.ledger_id}

        # mail is stored in the ledger it is handed to, and wakes only that ledger's phones
        app["notifier"].sent.clear()
        mine = await app["ingest"].ingest("g1", fixture("qris"), "main")
        theirs = await app["ingest"].ingest("g1", fixture("card"), partner.ledger_id)  # same Gmail id, other mailbox
        assert not theirs.duplicate
        assert app["notifier"].sent == [["https://ntfy.sh/up-owner"], ["https://ntfy.sh/up-partner"]]
        assert [t.id for t in await app["txns"].queue(owner, None)] == [mine.transaction_id]
        assert [t.id for t in await app["txns"].queue(partner, None)] == [theirs.transaction_id]
        assert [t.id for t in await app["txns"].inbox(partner)] == [theirs.transaction_id]

        # neither can reach the other's transaction, even by id
        with pytest.raises(NotFound):
            await app["txns"].get(partner, mine.transaction_id)
        with pytest.raises(NotFound):
            await app["txns"].categorize(partner, mine.transaction_id, None, 1, ignore=True)
        with pytest.raises(NotFound):
            await app["txns"].mark_written(partner, mine.transaction_id)
        food = next(c for c in await app["cats"].list(owner) if c.name == "Food")
        with pytest.raises(NotFound):  # nor use the other's category
            await app["txns"].categorize(partner, theirs.transaction_id, food.id, 1)
        assert (await app["reports"].summary(partner, "2026-12"))["by_category"] == {}

        # tokens: valid until revoked; only allowed addresses get a session
        assert (await app["auth"].session_for_token(token)).user.id == owner.user.id
        assert await app["auth"].session_for_token("not-a-token") is None
        app["settings"].allowed_emails = ["owner@example.com"]
        assert await app["auth"].session_for_token(partner_token) is None
        with pytest.raises(Forbidden):
            await app["auth"].sign_in("sub-partner", "partner@example.com")

    asyncio.run(go())


def test_app_code_is_one_time_short_lived_and_needs_the_verifier(app):
    async def go():
        user, _ = await app["auth"].sign_in("sub-owner", "owner@example.com")
        code = await app["auth"].issue_app_code(user.id, pkce_challenge(VERIFIER))
        with pytest.raises(Forbidden):
            await app["auth"].redeem(code, "w" * 43, "thief")  # wrong verifier
        with pytest.raises(NotFound):
            await app["auth"].redeem(code, VERIFIER, "phone")  # and the code is gone after any try

        code = await app["auth"].issue_app_code(user.id, pkce_challenge(VERIFIER))
        await app["auth"].redeem(code, VERIFIER, "phone")
        with pytest.raises(NotFound):
            await app["auth"].redeem(code, VERIFIER, "again")  # single use

        code = await app["auth"].issue_app_code(user.id, pkce_challenge(VERIFIER))
        app["clock"].current = NOW + timedelta(minutes=3)
        with pytest.raises(NotFound):
            await app["auth"].redeem(code, VERIFIER, "late")

    asyncio.run(go())


def test_pkce_matches_rfc_7636():
    assert pkce_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk") == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"


def test_sign_in_state_is_one_time(app):
    async def go():
        with pytest.raises(AppError):
            await app["auth"].start("short", pkce_challenge(VERIFIER))
        with pytest.raises(AppError):
            await app["auth"].start("a" * 20, "not-a-challenge")
        state, verifier = await app["auth"].start("a" * 20, pkce_challenge(VERIFIER))
        row = await app["auth"].claim(state)
        assert row == {"app_state": "a" * 20, "app_challenge": pkce_challenge(VERIFIER), "google_verifier": verifier}
        assert await app["auth"].claim(state) is None
        late, _ = await app["auth"].start("b" * 20, pkce_challenge(VERIFIER))
        app["clock"].current = NOW + timedelta(minutes=11)
        assert await app["auth"].claim(late) is None

    asyncio.run(go())


def test_owner_paired_before_sign_in_keeps_their_ledger():
    """The owner's user from code pairing is taken over at their first Google sign-in, ledger and all."""

    async def go():
        db = SqliteDatabase()
        repo = Repository(db)
        clock = FixedClock(NOW)
        settings = Settings(allowed_emails=["owner@example.com", "partner@example.com"])
        await db.execute("INSERT INTO ledgers (id, name, created_at) VALUES ('main', 'Family', '2026-12-01T00:00:00Z')")
        await db.execute(
            "INSERT INTO users (id, firebase_uid, email, display_name, created_at) "
            "VALUES ('u-old', 'device:abc', 'Owner@Example.com', 'Owner', '2026-12-01T00:00:00Z')"
        )
        await db.execute(
            "INSERT INTO ledger_members (ledger_id, user_id, role, notify, joined_at) "
            "VALUES ('main', 'u-old', 'owner', 1, '2026-12-01T00:00:00Z')"
        )
        auth = AuthService(repo, clock, settings)
        # someone else's account doesn't take it over
        partner, partner_ledger = await auth.sign_in("sub-partner", "partner@example.com")
        assert partner.id != "u-old" and partner_ledger != "main"
        user, ledger = await auth.sign_in("sub-owner", "owner@example.com")
        assert (user.id, ledger) == ("u-old", "main")
        assert (await repo.user("u-old")).firebase_uid == "google:sub-owner"
        again, _ = await auth.sign_in("sub-owner", "owner@example.com")
        assert again.id == "u-old"

    asyncio.run(go())


def test_phones_can_be_listed_and_removed(app):
    async def go():
        _, phone = await sign_in(app, name="Pixel")
        tablet_token, tablet = await sign_in(app, name="Tablet")
        _, partner = await sign_in(app, "partner@example.com", "Partner phone")
        listed = await app["auth"].devices(phone)
        assert [(d["name"], d["current"]) for d in listed] == [("Pixel", True), ("Tablet", False)]
        tablet_id = listed[1]["id"]
        with pytest.raises(NotFound):
            await app["auth"].remove_device(partner, tablet_id)  # not theirs
        with pytest.raises(NotFound):
            await app["auth"].remove_device(phone, "zz")
        await app["auth"].remove_device(phone, tablet_id)
        assert await app["auth"].session_for_token(tablet_token) is None
        assert [d["name"] for d in await app["auth"].devices(phone)] == ["Pixel"]

    asyncio.run(go())


def test_push_endpoints_must_be_on_an_allowed_server(app):
    async def go():
        owner = await owner_session(app)
        for bad in ["http://ntfy.sh/up1", "https://evil.example/up1", "https://user:pw@ntfy.sh/x", "https://ntfy.sh:8443/x",
                    "https://ntfy.sh.evil.example/x"]:
            with pytest.raises(AppError):
                await app["auth"].set_push_endpoint(owner, bad)
        await app["auth"].set_push_endpoint(owner, "https://ntfy.sh/upAbC123?up=1")
        assert await app["repo"].push_endpoints("main") == ["https://ntfy.sh/upAbC123?up=1"]
        await app["auth"].unpair(owner)
        assert await app["repo"].push_endpoints("main") == []

    asyncio.run(go())


def test_ingest_wakes_phones_categorize_and_rules(app):
    async def go():
        owner = await owner_session(app)
        await sign_in(app, name="old phone", endpoint="https://ntfy.sh/up-dead")
        r = await app["ingest"].ingest("g1", fixture("qris"))
        assert r.outcome == "transaction" and r.notified == 1
        assert set(app["notifier"].sent[0]) == {"https://ntfy.sh/up-owner", "https://ntfy.sh/up-dead"}
        # the gone endpoint is dropped
        assert await app["repo"].push_endpoints("main") == ["https://ntfy.sh/up-owner"]
        assert "raw/main/g1.eml" in app["blobs"].data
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


def test_rejected_and_review_mails_are_recorded(app):
    async def go():
        await owner_session(app)
        assert (await app["ingest"].ingest("s1", fixture("spoofed_sender"))).outcome == "rejected"
        assert (await app["ingest"].ingest("s2", fixture("unknown_with_amount"))).outcome == "needs_review"
        assert (await app["ingest"].ingest("s3", fixture("contact_added"))).outcome == "skipped"
        assert "raw/main/s3.eml" not in app["blobs"].data

    asyncio.run(go())


def test_sync_uses_history_and_renews_watch(app):
    async def go():
        await owner_session(app)
        await app["repo"].save_gmail_account("main", "owner@example.com", "Label_1", NOW)
        mail = FakeMail({"a": fixture("qris"), "b": fixture("card")}, history=None)
        sync = SyncService(app["repo"], app["clock"], app["settings"], mail, app["ingest"], "owner@example.com")
        out = await sync.sync(max_messages=5)
        assert mail.watched == 1 and out["processed"] == {"transaction": 2}
        conn = await app["repo"].gmail_account("owner@example.com")
        assert conn["history_id"] == "100"
        mail.history = (["a", "c"], "120")
        mail.messages["c"] = fixture("topup")
        out = await sync.sync(max_messages=5)
        assert mail.watched == 1  # watch still valid for days
        assert out["processed"] == {"transaction": 1}
        assert (await app["repo"].gmail_account("owner@example.com"))["history_id"] == "120"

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
        assert (await app["repo"].gmail_account("owner@example.com"))["history_id"] == "100"  # not finished yet
        second = await sync.sync()
        assert second["left"] == 0 and sum(second["processed"].values()) == 1
        assert (await app["repo"].gmail_account("owner@example.com"))["history_id"] == "130"

    asyncio.run(go())


def test_queue_since_and_written(app):
    """A phone pulls the queue, writes entries, and marks them written; picks from another phone show up as changes."""

    async def go():
        owner = await owner_session(app)
        _, kid = await sign_in(app, name="Second phone", endpoint="https://ntfy.sh/up-kid")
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


def test_migration_0005_signs_everyone_out_and_keys_mail_by_mailbox():
    """0005 keeps stored mail and transactions, revokes code-paired phones and drops pairing and invites."""
    import sqlite3
    from pathlib import Path

    migrations = sorted((Path(__file__).parents[1] / "migrations").glob("*.sql"))
    conn = sqlite3.connect(":memory:")
    for f in migrations[:4]:
        conn.executescript(f.read_text())
    conn.executescript(
        """
        INSERT INTO ledgers (id, name, created_at) VALUES ('main', 'Family', '2026-12-01T00:00:00Z');
        INSERT INTO users (id, firebase_uid, email, display_name, created_at)
          VALUES ('u1', 'device:1', 'owner@example.com', 'Owner', '2026-12-01T00:00:00Z');
        INSERT INTO device_tokens (token_hash, user_id, name, push_endpoint, created_at)
          VALUES ('h1', 'u1', 'Pixel', 'https://ntfy.sh/up1', '2026-12-01T00:00:00Z');
        INSERT INTO raw_emails (gmail_id, message_id, ledger_id, outcome, parser_version, received_at)
          VALUES ('g1', '<m1>', 'main', 'transaction', '1', '2026-12-01T00:00:00Z');
        INSERT INTO gmail_accounts (ledger_id, email, label_id) VALUES ('main', 'partner@example.com', 'L1');
        INSERT INTO transactions (id, ledger_id, source_message_id, method, direction, amount_idr, occurred_at, created_at)
          VALUES ('t1', 'main', '<m1>', 'qris', 'out', 1000, '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z');
        """
    )
    conn.executescript(migrations[4].read_text())
    assert conn.execute("SELECT revoked_at IS NOT NULL, push_endpoint FROM device_tokens").fetchall() == [(1, None)]
    assert conn.execute("SELECT ledger_id, gmail_id, message_id FROM raw_emails").fetchall() == [("main", "g1", "<m1>")]
    # the same Gmail id from another mailbox's ledger is a different mail now
    conn.execute("INSERT INTO ledgers (id, name, created_at) VALUES ('p', 'Partner', '2026-12-01T00:00:00Z')")
    conn.execute(
        "INSERT INTO raw_emails (gmail_id, message_id, ledger_id, outcome, parser_version, received_at) "
        "VALUES ('g1', '<m9>', 'p', 'transaction', '1', '2026-12-01T00:00:00Z')"
    )
    with pytest.raises(sqlite3.IntegrityError):  # one mailbox feeds one ledger
        conn.execute("INSERT INTO gmail_accounts (ledger_id, email, label_id) VALUES ('p', 'partner@example.com', 'L1')")
    assert conn.execute("SELECT count(*) FROM transactions").fetchone() == (1,)
    tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type = 'table'")}
    assert {"auth_requests", "app_codes"} <= tables and not {"pairing_codes", "invites"} & tables


def test_owner_names_can_belong_to_one_person():
    from jago.application.services import profile_for
    from jago.infrastructure.container import split_per_person

    shared, own = split_per_person(["BUDI SANTOSO", "Partner@Example.com=SITI AMINAH", "partner@example.com=SITI A"])
    assert shared == ["BUDI SANTOSO"] and own == {"partner@example.com": ["SITI AMINAH", "SITI A"]}
    settings = Settings(owner=OwnerProfile(names=shared), owners_by_email={"partner@example.com": OwnerProfile(names=own["partner@example.com"])})
    assert profile_for(settings, "partner@example.com").is_owner_name("Siti Aminah")
    assert profile_for(settings, "partner@example.com").is_owner_name("Budi Santoso")  # plain entries count for everyone
    assert not profile_for(settings, "owner@example.com").is_owner_name("Siti Aminah")
