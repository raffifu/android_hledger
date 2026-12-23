"""End-to-end through FastAPI, with Google's endpoints faked over the Http port."""

import asyncio
import base64
import json
from datetime import datetime, timezone
from urllib.parse import parse_qs, urlparse

import pytest
from conftest import fixture
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives import hashes
from fastapi.testclient import TestClient

from jago.api.app import create_app
from jago.application.services import pkce_challenge
from jago.application.ports import HttpResponse
from jago.infrastructure.container import Config, Container
from jago.infrastructure.crypto_py import PyCrypto
from jago.infrastructure.jwt import GOOGLE_JWKS, b64url_encode
from jago.infrastructure.local import FixedClock, MemoryBlobs, MemoryKV, SqliteDatabase
from jago.domain.classify import CashMode

NOW = datetime(2026, 12, 12, 3, 0, tzinfo=timezone.utc)
KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)
PEM = KEY.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()).decode()
NUMS = KEY.public_key().public_numbers()
JWK = {"kty": "RSA", "kid": "k1", "alg": "RS256", "n": b64url_encode(NUMS.n.to_bytes(256, "big")), "e": b64url_encode(NUMS.e.to_bytes(3, "big"))}


def token(claims, kid="k1", key=KEY):
    h = b64url_encode(json.dumps({"alg": "RS256", "kid": kid}).encode())
    p = b64url_encode(json.dumps(claims).encode())
    sig = key.sign(f"{h}.{p}".encode(), padding.PKCS1v15(), hashes.SHA256())
    return f"{h}.{p}.{b64url_encode(sig)}"


class FakeGoogle:
    def __init__(self):
        self.calls = []
        self.auth = []
        self.mail = {"m1": fixture("qris"), "m2": fixture("transfer_own")}
        # Other people's mailboxes, by access token. Any other token reads ``mail``.
        self.mailboxes = {"at-partner": {"p1": fixture("card")}}
        self.verified = True
        self.pushes = []

    def box(self, headers):
        return self.mailboxes.get((headers or {}).get("authorization", "").removeprefix("Bearer "), self.mail)

    async def request(self, method, url, headers=None, body=None):
        self.calls.append((method, url.split("?")[0]))
        self.auth.append((url.split("?")[0], (headers or {}).get("authorization")))
        if url.startswith("https://oauth2.googleapis.com/token") and "grant_type=authorization_code" in (body or ""):
            code = body.split("code=")[1].split("&")[0]  # the code names the account in these tests
            assert "code_verifier=" in body
            scope = "openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/gmail.readonly"
            id_token = token({"iss": "https://accounts.google.com", "aud": "cid", "sub": "sub-" + code,
                              "email": code + "@example.com", "email_verified": self.verified,
                              "iat": NOW.timestamp(), "exp": NOW.timestamp() + 3600})
            return HttpResponse(200, json.dumps(
                {"access_token": "at-" + code, "refresh_token": "rt-" + code, "expires_in": 3600, "scope": scope,
                 "id_token": id_token}).encode())
        if url.endswith("/users/me/profile"):
            who = (headers or {}).get("authorization", "").removeprefix("Bearer at-")
            return HttpResponse(200, json.dumps({"emailAddress": who.capitalize() + "@Example.com"}).encode())
        if url.endswith("/users/me/labels"):
            return HttpResponse(200, json.dumps({"labels": [{"id": "Label_7", "name": "Jago"}]}).encode())
        if url == GOOGLE_JWKS:
            return HttpResponse(200, json.dumps({"keys": [JWK]}).encode(), {"cache-control": "public, max-age=3600"})
        if url.startswith("https://oauth2.googleapis.com/token"):
            return HttpResponse(200, json.dumps({"access_token": "at", "expires_in": 3600}).encode())
        if "/users/me/watch" in url:
            return HttpResponse(200, json.dumps({"historyId": "500", "expiration": str(int(NOW.timestamp() * 1000) + 7 * 86400000)}).encode())
        if "/users/me/history" in url:
            return HttpResponse(404, b'{"error":{"status":"NOT_FOUND"}}')
        if "/users/me/messages?" in url:
            return HttpResponse(200, json.dumps({"messages": [{"id": m} for m in reversed(self.box(headers))]}).encode())
        if "/users/me/messages/" in url:
            mid = url.split("/messages/")[1].split("?")[0]
            raw = base64.urlsafe_b64encode(self.box(headers)[mid]).decode().rstrip("=")
            return HttpResponse(200, json.dumps({"raw": raw}).encode())
        if url.startswith("https://ntfy.sh/"):
            self.pushes.append((url, body, headers))
            return HttpResponse(410 if "gone" in url else 200, b"{}")
        raise AssertionError("unexpected request " + url)


@pytest.fixture
def env():
    google = FakeGoogle()
    kv = MemoryKV()
    db = SqliteDatabase()
    config = Config(
        allowed_emails=["owner@example.com", "partner@example.com"], owner_names=["Budi Santoso"],
        owner_account_last4=[], cash_mode=CashMode.ASSET, public_url="https://jago.example.workers.dev",
        google_client_id="cid", google_client_secret="secret", pubsub_topic="projects/p/topics/jago",
        pubsub_service_account="gmail-push@p.iam.gserviceaccount.com", admin_token="admin-secret",
    )
    container = Container(config, db, kv, MemoryBlobs(), google, PyCrypto(), FixedClock(NOW))

    async def factory(_):
        return container

    client = TestClient(create_app(factory))
    return client, container, google, kv


def push_headers(container, **extra):
    claims = {"iss": "https://accounts.google.com", "aud": container.config.pubsub_audience,
              "email": container.config.pubsub_service_account, "email_verified": True,
              "iat": NOW.timestamp(), "exp": NOW.timestamp() + 3600}
    claims.update(extra)
    return {"authorization": "Bearer " + token(claims)}


VERIFIER = "app-verifier-" + "x" * 40


def sign_in(client, who="owner", endpoint="https://ntfy.sh/upOwner123?up=1", name="Pixel"):
    """The whole browser round trip: app → Worker → Google → Worker → app, then the code for a token."""
    app_state = "state-" + who + "-0123456789"
    start = client.get("/auth/start", params={"code_challenge": pkce_challenge(VERIFIER), "state": app_state},
                       follow_redirects=False)
    assert start.status_code == 302
    google = parse_qs(urlparse(start.headers["location"]).query)
    assert google["code_challenge_method"] == ["S256"] and "openid" in google["scope"][0]
    back = client.get("/auth/google/callback", params={"state": google["state"][0], "code": who}, follow_redirects=False)
    assert back.status_code == 302, back.text
    to_app = urlparse(back.headers["location"])
    assert (to_app.scheme, to_app.netloc) == ("app.hledgerapp", "jago-auth")
    q = parse_qs(to_app.query)
    assert q["state"] == [app_state]
    r = client.post("/auth/token", json={"code": q["code"][0], "code_verifier": VERIFIER, "device_name": name})
    assert r.status_code == 200 and r.json()["email"] == who + "@example.com"
    headers = {"authorization": "Bearer " + r.json()["token"]}
    if endpoint:
        assert client.put("/devices/me/push", headers=headers, json={"endpoint": endpoint}).status_code == 204
    return headers


def start_google(client, app_state="state-anyone-0123456789"):
    start = client.get("/auth/start", params={"code_challenge": pkce_challenge(VERIFIER), "state": app_state},
                       follow_redirects=False)
    return parse_qs(urlparse(start.headers["location"]).query)["state"][0]


def test_full_flow(env):
    client, container, google, kv = env
    owner = sign_in(client)
    me = client.get("/me", headers=owner).json()
    assert me["role"] == "owner" and me["email"] == "owner@example.com"

    # each push parses one mail (free plan CPU limit), so two pushes bring in both mails
    for _ in range(2):
        r = client.post("/pubsub/push", headers=push_headers(container), json={"message": {"data": "e30="}})
        assert r.status_code == 204
    # one content-free wake-up per new transaction, to the phone's ntfy endpoint
    assert [(u, b) for u, b, _ in google.pushes] == [("https://ntfy.sh/upOwner123?up=1", b"sync")] * 2

    queue = client.get("/queue", headers=owner).json()
    assert len(queue["items"]) == 2 and {c["name"] for c in queue["categories"]} >= {"Food", "Home"}
    assert all("source_account" in i for i in queue["items"])
    since = queue["now"]
    inbox = client.get("/transactions/inbox", headers=owner).json()
    assert len(inbox) == 1 and inbox[0]["amount_idr"] == 45000
    food = next(c for c in queue["categories"] if c["name"] == "Food")
    t = client.post(f"/transactions/{inbox[0]['id']}/categorize", headers=owner,
                    json={"category_id": food["id"], "version": 1, "note": "lunch"}).json()
    assert t["category_id"] == food["id"] and t["version"] == 2
    stale = client.post(f"/transactions/{inbox[0]['id']}/categorize", headers=owner, json={"category_id": food["id"], "version": 1})
    assert stale.status_code == 409

    changed = client.get("/queue", headers=owner, params={"since": since}).json()["items"]
    assert inbox[0]["id"] in [x["id"] for x in changed]
    w = client.post(f"/transactions/{inbox[0]['id']}/written", headers=owner, json={})
    assert w.status_code == 200 and w.json()["written_at"]
    assert len(client.get("/queue", headers=owner).json()["items"]) == 1

    journal = client.get("/export/journal", headers=owner)
    assert journal.status_code == 200 and "Expenses:Food  45000 IDR" in journal.text
    assert "Assets:Other-bank:Bni  300000 IDR" in journal.text
    summary = client.get("/summary", headers=owner, params={"month": "2026-12"}).json()
    assert summary["by_category"] == {"Food": 45000}


def test_each_person_sees_only_their_own(env):
    client, container, google, kv = env
    owner = sign_in(client, "owner")
    partner = sign_in(client, "partner", endpoint="https://ntfy.sh/upPartner9?up=1")
    # each signed-in mailbox is linked to its own person's ledger, with its own Google sign-in
    accounts = {a["email"]: a["ledger_id"] for a in asyncio.run(container.repo.gmail_accounts())}
    assert accounts["owner@example.com"] == "main" and accounts["partner@example.com"] not in ("main", None)
    assert asyncio.run(kv.get("gmail:partner@example.com:refresh_token")) == "rt-partner"

    for _ in range(3):  # one mail per request: the owner's two and the partner's one
        assert client.post("/admin/sync", headers={"x-admin-token": "admin-secret"}).status_code == 200
    mine = client.get("/queue", headers=owner).json()["items"]
    theirs = client.get("/queue", headers=partner).json()["items"]
    assert len(mine) == 2 and len(theirs) == 1 and theirs[0]["method"] == "card"
    assert not {t["id"] for t in mine} & {t["id"] for t in theirs}
    # the partner's card payment woke only the partner's phone
    assert [u for u, _, _ in google.pushes].count("https://ntfy.sh/upPartner9?up=1") == 1

    my_txn = mine[0]["id"]
    assert client.get(f"/transactions/{my_txn}", headers=partner).status_code == 404
    assert client.get(f"/transactions/{my_txn}/history", headers=partner).status_code == 404
    assert client.post(f"/transactions/{my_txn}/categorize", headers=partner, json={"category_id": None, "version": 1, "ignore": True}).status_code == 404
    assert client.post(f"/transactions/{my_txn}/written", headers=partner, json={}).status_code == 404
    assert "45000" not in client.get("/export/journal", headers=partner).text
    assert all(t["id"] != my_txn for t in client.get("/transactions", headers=partner).json())


def test_sign_in_refuses_strangers_and_replays(env):
    client, container, google, kv = env
    # an address outside the allow-list: nothing stored, no code for the app
    state = start_google(client)
    r = client.get("/auth/google/callback", params={"state": state, "code": "stranger"}, follow_redirects=False)
    assert r.status_code == 403 and "error=not_allowed" in r.text and "code=" not in r.text
    assert asyncio.run(kv.get("gmail:stranger@example.com:refresh_token")) is None
    # the same Google answer can't be used twice, nor a made-up state
    assert client.get("/auth/google/callback", params={"state": state, "code": "owner"}).status_code == 400
    assert client.get("/auth/google/callback", params={"state": "forged", "code": "owner"}).status_code == 400
    # Google not vouching for the email is refused
    google.verified = False
    state = start_google(client)
    r = client.get("/auth/google/callback", params={"state": state, "code": "owner"}, follow_redirects=False)
    assert r.status_code == 400 and "code=" not in r.text
    google.verified = True
    # cancelled at Google: back to the app with an error, nothing else
    state = start_google(client)
    r = client.get("/auth/google/callback", params={"state": state, "error": "access_denied"}, follow_redirects=False)
    assert r.status_code == 400 and "error=cancelled" in r.text
    # malformed starts
    assert client.get("/auth/start", params={"code_challenge": "short", "state": "x" * 20}).status_code == 400
    assert client.get("/auth/start", params={"code_challenge": pkce_challenge(VERIFIER), "state": "x" * 20,
                                             "code_challenge_method": "plain"}).status_code == 400


def test_app_code_needs_the_apps_verifier(env):
    client, container, google, kv = env
    state = start_google(client)
    back = client.get("/auth/google/callback", params={"state": state, "code": "owner"}, follow_redirects=False)
    code = parse_qs(urlparse(back.headers["location"]).query)["code"][0]
    stolen = client.post("/auth/token", json={"code": code, "code_verifier": "y" * 43})
    assert stolen.status_code == 403
    # a wrong verifier uses the code up
    assert client.post("/auth/token", json={"code": code, "code_verifier": VERIFIER}).status_code == 404


def test_auth_rules(env):
    client, container, google, kv = env
    assert client.get("/me").status_code == 401
    assert client.get("/me", headers={"authorization": "Bearer made-up"}).status_code == 401
    owner = sign_in(client, endpoint=None)
    assert client.delete("/devices/me", headers=owner).status_code == 204
    assert client.get("/me", headers=owner).status_code == 401  # signed out at once
    # taken off the allow-list: every phone of theirs stops at its next request
    partner = sign_in(client, "partner", endpoint=None)
    container.settings.allowed_emails = ["owner@example.com"]
    assert client.get("/queue", headers=partner).status_code == 401


def test_old_pairing_routes_are_gone(env):
    client, *_ = env
    assert client.post("/pair", json={"code": "ABCDEFGH"}).status_code in (404, 405)
    assert client.get("/setup/pair", params={"token": "admin-secret"}).status_code == 404
    assert client.post("/admin/pairing-code", headers={"x-admin-token": "admin-secret"}).status_code == 404
    assert client.get("/setup/google/start", params={"token": "admin-secret"}).status_code == 404


def test_devices_over_http(env):
    client, *_ = env
    pixel = sign_in(client, endpoint=None, name="Pixel")
    tablet = sign_in(client, endpoint=None, name="Tablet")
    listed = client.get("/devices", headers=pixel).json()
    assert [(d["name"], d["current"]) for d in listed] == [("Pixel", True), ("Tablet", False)]
    assert client.delete(f"/devices/{listed[1]['id']}", headers=pixel).status_code == 204
    assert client.get("/me", headers=tablet).status_code == 401
    assert client.delete("/devices/0000000000000000", headers=pixel).status_code == 404


def test_push_endpoint_is_checked(env):
    client, container, google, kv = env
    owner = sign_in(client, endpoint=None)
    r = client.put("/devices/me/push", headers=owner, json={"endpoint": "https://attacker.example/hook"})
    assert r.status_code == 400
    assert client.put("/devices/me/push", headers=owner, json={"endpoint": "https://ntfy.sh/upgone1?up=1"}).status_code == 204
    client.post("/pubsub/push", headers=push_headers(container))
    # ntfy said 410: the endpoint is dropped, so the next transaction sends nothing
    assert len(google.pushes) == 1
    client.post("/pubsub/push", headers=push_headers(container))
    assert len(google.pushes) == 1


def test_pubsub_rejects_wrong_sender(env):
    client, container, google, kv = env
    r = client.post("/pubsub/push", headers=push_headers(container, email="attacker@evil.example"), json={})
    assert r.status_code == 401
    r = client.post("/pubsub/push", headers=push_headers(container, aud="https://elsewhere"), json={})
    assert r.status_code == 401
    other_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    claims = {"iss": "https://accounts.google.com", "aud": container.config.pubsub_audience,
              "email": container.config.pubsub_service_account, "email_verified": True,
              "iat": NOW.timestamp(), "exp": NOW.timestamp() + 3600}
    forged = {"authorization": "Bearer " + token(claims, key=other_key)}
    assert client.post("/pubsub/push", headers=forged, json={}).status_code == 401


def test_admin_guarded(env):
    client, container, google, kv = env
    assert client.post("/admin/sync").status_code == 403
    assert client.post("/admin/sync", headers={"x-admin-token": "nope"}).status_code == 403
    assert client.post("/admin/sync", headers={"x-admin-token": "admin-secret"}).json() == {"status": "not_connected"}
    assert client.get("/admin/gmail", params={"token": "admin-secret"}).status_code == 403  # header only


def test_google_tokens_are_cached(env):
    client, container, google, kv = env
    sign_in(client)
    # After sign-in the access token and Google's signing keys are cached: a push needs neither again.
    google.calls.clear()
    client.post("/pubsub/push", headers=push_headers(container))
    google.mail["m3"] = fixture("card")
    client.post("/pubsub/push", headers=push_headers(container))
    assert not [c for c in google.calls if "oauth2.googleapis.com/token" in c[1] or "certs" in c[1]]


def test_public_pages_need_no_token(env):
    client, *_ = env
    home = client.get("/")
    assert home.status_code == 200 and "/privacy" in home.text
    privacy = client.get("/privacy")
    assert privacy.status_code == 200 and "read-only" in privacy.text


def push_body(email):
    data = base64.b64encode(json.dumps({"emailAddress": email, "historyId": "900"}).encode()).decode()
    return {"message": {"data": data, "messageId": "1"}, "subscription": "projects/p/subscriptions/jago"}


def test_push_reads_only_that_mailbox_and_admin_can_disconnect(env):
    client, container, google, kv = env
    sign_in(client, "owner")
    sign_in(client, "partner")
    admin = {"x-admin-token": "admin-secret"}
    listed = client.get("/admin/gmail", headers=admin).json()
    assert [a["email"] for a in listed] == ["owner@example.com", "partner@example.com"]
    assert all("history_id" not in a for a in listed)

    google.auth.clear()
    r = client.post("/pubsub/push", headers=push_headers(container), json=push_body("partner@example.com"))
    assert r.status_code == 204
    assert {a for url, a in google.auth if "gmail.googleapis.com" in url} == {"Bearer at-partner"}

    google.auth.clear()
    out = client.post("/admin/sync", headers=admin).json()
    assert set(out["accounts"]) == {"owner@example.com", "partner@example.com"}

    assert client.delete("/admin/gmail/partner@example.com", headers={"x-admin-token": "nope"}).status_code == 403
    assert client.delete("/admin/gmail/Partner@Example.com", headers=admin).status_code == 204
    assert asyncio.run(kv.get("gmail:partner@example.com:refresh_token")) is None
    assert [a["email"] for a in client.get("/admin/gmail", headers=admin).json()] == ["owner@example.com"]
    assert client.delete("/admin/gmail/partner@example.com", headers=admin).status_code == 404


def test_push_for_unknown_account_syncs_all(env):
    client, container, google, kv = env
    sign_in(client)
    google.calls.clear()
    r = client.post("/pubsub/push", headers=push_headers(container), json=push_body("nobody@example.com"))
    assert r.status_code == 204
    assert any("gmail.googleapis.com" in url for _, url in google.calls)


def test_partners_mailbox_moves_out_of_the_shared_ledger(env):
    """A mailbox that fed the old shared ledger moves to its person's own ledger at their sign-in, from now on."""
    client, container, google, kv = env
    sign_in(client, "owner")
    asyncio.run(container.repo.save_gmail_account("main", "partner@example.com", "Label_7", NOW))
    asyncio.run(container.repo.update_sync_state("main", "partner@example.com", "777", NOW))
    sign_in(client, "partner")
    moved = asyncio.run(container.repo.gmail_account("partner@example.com"))
    assert moved["ledger_id"] != "main" and moved["history_id"] == "777"  # no old mail read again
