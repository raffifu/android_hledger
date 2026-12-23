"""End-to-end through FastAPI, with Google's endpoints faked over the Http port."""

import asyncio
import base64
import json
from datetime import datetime, timezone

import pytest
from conftest import fixture
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives import hashes
from fastapi.testclient import TestClient

from jago.api.app import create_app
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
        self.pushes = []

    async def request(self, method, url, headers=None, body=None):
        self.calls.append((method, url.split("?")[0]))
        self.auth.append((url.split("?")[0], (headers or {}).get("authorization")))
        if url.startswith("https://oauth2.googleapis.com/token") and "grant_type=authorization_code" in (body or ""):
            code = body.split("code=")[1].split("&")[0]  # the code names the account in these tests
            scope = "https://www.googleapis.com/auth/gmail.readonly"
            return HttpResponse(200, json.dumps(
                {"access_token": "at-" + code, "refresh_token": "rt-" + code, "expires_in": 3600, "scope": scope}).encode())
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
            return HttpResponse(200, json.dumps({"messages": [{"id": "m2"}, {"id": "m1"}]}).encode())
        if "/users/me/messages/" in url:
            mid = url.split("/messages/")[1].split("?")[0]
            raw = base64.urlsafe_b64encode(self.mail[mid]).decode().rstrip("=")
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
        owner_emails=["owner@example.com"], owner_names=["Budi Santoso"],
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


def connect_gmail(container, email="owner@example.com"):
    asyncio.run(container.repo.save_gmail_account("main", email, "Label_7", NOW))
    asyncio.run(container.kv.put(f"gmail:{email}:refresh_token", "rt"))


def pair_owner(client, endpoint="https://ntfy.sh/upOwner123?up=1"):
    code = client.post("/admin/pairing-code", headers={"x-admin-token": "admin-secret"}).json()["code"]
    r = client.post("/pair", json={"code": code, "device_name": "Pixel"})
    assert r.status_code == 201 and r.json()["role"] == "owner"
    headers = {"authorization": "Bearer " + r.json()["token"]}
    if endpoint:
        assert client.put("/devices/me/push", headers=headers, json={"endpoint": endpoint}).status_code == 204
    return headers


def test_full_flow(env):
    client, container, google, kv = env
    owner = pair_owner(client)
    assert client.get("/me", headers=owner).json()["role"] == "owner"

    connect_gmail(container)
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


def test_auth_rules(env):
    client, container, google, kv = env
    assert client.get("/me").status_code == 401
    assert client.get("/me", headers={"authorization": "Bearer made-up"}).status_code == 401
    assert client.post("/pair", json={"code": "WRONG123"}).status_code == 404
    owner = pair_owner(client, endpoint=None)
    assert client.delete("/devices/me", headers=owner).status_code == 204
    assert client.get("/me", headers=owner).status_code == 401  # unpaired at once


def test_push_endpoint_is_checked(env):
    client, container, google, kv = env
    owner = pair_owner(client, endpoint=None)
    r = client.put("/devices/me/push", headers=owner, json={"endpoint": "https://attacker.example/hook"})
    assert r.status_code == 400
    assert client.put("/devices/me/push", headers=owner, json={"endpoint": "https://ntfy.sh/upgone1?up=1"}).status_code == 204
    connect_gmail(container)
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


def test_invites_over_http(env):
    client, container, google, kv = env
    owner = pair_owner(client)
    code = client.post("/invites", headers=owner, json={"role": "viewer"}).json()["code"]
    r = client.post("/pair", json={"code": code, "device_name": "Kid"})
    assert r.status_code == 201 and r.json()["role"] == "viewer"
    kid = {"authorization": "Bearer " + r.json()["token"]}
    assert client.get("/queue", headers=kid).status_code == 403
    assert client.get("/transactions/inbox", headers=kid).status_code == 200
    members = client.get("/members", headers=owner).json()
    assert sorted(m["role"] for m in members) == ["owner", "viewer"]
    viewer_id = next(m["user_id"] for m in members if m["role"] == "viewer")
    assert client.delete(f"/members/{viewer_id}", headers=owner).status_code == 204
    assert client.get("/transactions/inbox", headers=kid).status_code == 401


def test_admin_and_setup_guarded(env):
    client, container, google, kv = env
    assert client.post("/admin/sync").status_code == 403
    assert client.post("/admin/sync", headers={"x-admin-token": "nope"}).status_code == 403
    assert client.post("/admin/sync", headers={"x-admin-token": "admin-secret"}).json() == {"status": "not_connected"}
    assert client.post("/admin/pairing-code", headers={"x-admin-token": "nope"}).status_code == 403
    assert client.get("/setup/pair", params={"token": "nope"}).status_code == 403
    page = client.get("/setup/pair", params={"token": "admin-secret"})
    assert page.status_code == 200 and page.headers["cache-control"] == "no-store"
    assert client.get("/setup/google/start", params={"token": "nope"}, follow_redirects=False).status_code == 403
    r = client.get("/setup/google/start", params={"token": "admin-secret"}, follow_redirects=False)
    assert r.status_code == 302 and "gmail.readonly" in r.headers["location"]
    assert client.get("/setup/google/callback", params={"state": "forged", "code": "x"}).status_code == 400


def test_google_tokens_are_cached(env):
    client, container, google, kv = env
    pair_owner(client)
    connect_gmail(container)
    client.post("/pubsub/push", headers=push_headers(container))
    token_calls = [c for c in google.calls if c[1].startswith("https://oauth2.googleapis.com/token")]
    assert len(token_calls) == 1  # one Gmail refresh
    # A second push reuses the cached access token and the cached signing keys.
    google.calls.clear()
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


def connect_over_http(client, who):
    start = client.get("/setup/google/start", params={"token": "admin-secret"}, follow_redirects=False)
    state = start.headers["location"].split("state=")[1].split("&")[0]
    return client.get("/setup/google/callback", params={"state": state, "code": who})


def test_several_gmail_accounts(env):
    client, container, google, kv = env
    container.config.owner_emails = ["owner@example.com", "partner@example.com"]
    pair_owner(client)

    first = connect_over_http(client, "owner")
    assert first.status_code == 200 and "owner@example.com" in first.text
    second = connect_over_http(client, "partner")
    assert second.status_code == 200 and "owner@example.com" in second.text and "partner@example.com" in second.text
    # Each account keeps its own Google sign-in.
    assert asyncio.run(kv.get("gmail:owner@example.com:refresh_token")) == "rt-owner"
    assert asyncio.run(kv.get("gmail:partner@example.com:refresh_token")) == "rt-partner"

    # Someone else's Google account is refused, and nothing of theirs is kept.
    assert connect_over_http(client, "stranger").status_code == 403
    assert asyncio.run(kv.get("gmail:stranger@example.com:refresh_token")) is None

    admin = {"x-admin-token": "admin-secret"}
    listed = client.get("/admin/gmail", headers=admin).json()
    assert [a["email"] for a in listed] == ["owner@example.com", "partner@example.com"]
    assert all("history_id" not in a for a in listed)

    # A push for one account reads only that account's mail.
    google.auth.clear()
    google.mail["m3"] = fixture("card")
    r = client.post("/pubsub/push", headers=push_headers(container), json=push_body("partner@example.com"))
    assert r.status_code == 204
    gmail_auth = {a for url, a in google.auth if "gmail.googleapis.com" in url}
    assert gmail_auth == {"Bearer at-partner"}

    # The cron and /admin/sync go through every account.
    google.auth.clear()
    out = client.post("/admin/sync", headers=admin).json()
    assert set(out["accounts"]) == {"owner@example.com", "partner@example.com"}
    assert {a for url, a in google.auth if "gmail.googleapis.com" in url} == {"Bearer at-owner", "Bearer at-partner"}

    # Disconnecting one account forgets its sign-in and leaves the other.
    assert client.delete("/admin/gmail/partner@example.com", headers={"x-admin-token": "nope"}).status_code == 403
    assert client.delete("/admin/gmail/Partner@Example.com", headers=admin).status_code == 204
    assert asyncio.run(kv.get("gmail:partner@example.com:refresh_token")) is None
    assert [a["email"] for a in client.get("/admin/gmail", headers=admin).json()] == ["owner@example.com"]
    assert client.delete("/admin/gmail/partner@example.com", headers=admin).status_code == 404


def test_push_for_unknown_account_syncs_all(env):
    client, container, google, kv = env
    pair_owner(client)
    connect_gmail(container)
    r = client.post("/pubsub/push", headers=push_headers(container), json=push_body("nobody@example.com"))
    assert r.status_code == 204
    assert any("gmail.googleapis.com" in url for _, url in google.calls)
