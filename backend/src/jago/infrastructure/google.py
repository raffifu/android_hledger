"""Google APIs over plain HTTPS: OAuth for Gmail and the Gmail API.

No Google SDK: the Worker only needs a handful of REST calls, and each one counts toward
the free plan's 50 subrequests per invocation.
"""

from __future__ import annotations

import base64
import hashlib
import json
from datetime import datetime, timezone
from typing import Any
from urllib.parse import quote, urlencode

from ..application.ports import Http, KeyValue

TOKEN_URL = "https://oauth2.googleapis.com/token"
AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
GMAIL = "https://gmail.googleapis.com/gmail/v1/users/me"
GMAIL_SCOPE = "https://www.googleapis.com/auth/gmail.readonly"
# Sign-in and Gmail in one trip: who you are (openid, email) and read-only access to your Jago label.
SIGN_IN_SCOPES = f"openid email {GMAIL_SCOPE}"
GOOGLE_ISSUERS = {"https://accounts.google.com", "accounts.google.com"}



def refresh_token_key(email: str) -> str:
    return f"gmail:{email.lower()}:refresh_token"


def access_token_key(email: str) -> str:
    return f"gmail:{email.lower()}:access_token"


class GoogleError(Exception):
    def __init__(self, what: str, status: int, body: bytes = b""):
        # Keep Google's error code, never the request (it may hold tokens).
        detail = ""
        try:
            err = json.loads(body or b"{}").get("error")
            detail = err if isinstance(err, str) else (err or {}).get("status", "")
        except ValueError:
            pass
        super().__init__(f"{what} failed: HTTP {status} {detail}".strip())
        self.status = status


def pkce_s256(verifier: str) -> str:
    return base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).rstrip(b"=").decode()


def _form(data: dict[str, str]) -> tuple[dict[str, str], str]:
    return {"content-type": "application/x-www-form-urlencoded"}, urlencode(data)


class GoogleOAuth:
    """Authorization-code flow with PKCE: signs a person in and connects their Gmail.

    Each connected account keeps its refresh token in KV. Google's tokens never leave the Worker.
    """

    def __init__(self, http: Http, kv: KeyValue, client_id: str, client_secret: str, redirect_uri: str):
        self.http, self.kv = http, kv
        self.client_id, self.client_secret, self.redirect_uri = client_id, client_secret, redirect_uri

    def consent_url(self, state: str, code_verifier: str, login_hint: str | None = None) -> str:
        params = {
            "client_id": self.client_id,
            "redirect_uri": self.redirect_uri,
            "response_type": "code",
            "scope": SIGN_IN_SCOPES,
            "access_type": "offline",
            "prompt": "consent select_account",  # always return a refresh token; let you pick the account
            "include_granted_scopes": "false",
            "state": state,
            "code_challenge": pkce_s256(code_verifier),
            "code_challenge_method": "S256",
        }
        if login_hint:
            params["login_hint"] = login_hint
        return AUTH_URL + "?" + urlencode(params)

    async def exchange_code(self, code: str, code_verifier: str) -> dict[str, Any]:
        """Returns Google's token response. Nothing is stored until ``save`` knows whose it is."""
        headers, body = _form(
            {
                "code": code,
                "client_id": self.client_id,
                "client_secret": self.client_secret,
                "redirect_uri": self.redirect_uri,
                "grant_type": "authorization_code",
                "code_verifier": code_verifier,
            }
        )
        resp = await self.http.request("POST", TOKEN_URL, headers, body)
        if not resp.ok:
            raise GoogleError("code exchange", resp.status, resp.body)
        data = resp.json()
        if GMAIL_SCOPE not in data.get("scope", "").split():
            raise GoogleError("code exchange (Gmail read access was not granted)", 400)
        if not data.get("refresh_token"):
            raise GoogleError("code exchange (no refresh token)", 400)
        if not data.get("id_token"):
            raise GoogleError("code exchange (no ID token)", 400)
        return data

    async def save(self, email: str, tokens: dict[str, Any]) -> None:
        await self.kv.put(refresh_token_key(email), tokens["refresh_token"])
        await self.kv.put(
            access_token_key(email), tokens["access_token"], max(60, int(tokens.get("expires_in", 3600)) - 300)
        )

    async def forget(self, email: str) -> None:
        await self.kv.delete(refresh_token_key(email))
        await self.kv.delete(access_token_key(email))

    def account(self, email: str) -> "GmailAuth":
        return GmailAuth(self, email)

    async def _refresh(self, email: str) -> str:
        refresh = await self.kv.get(refresh_token_key(email))
        if not refresh:
            raise GoogleError(f"Gmail account {email} is not connected", 401)
        headers, body = _form(
            {
                "client_id": self.client_id,
                "client_secret": self.client_secret,
                "refresh_token": refresh,
                "grant_type": "refresh_token",
            }
        )
        resp = await self.http.request("POST", TOKEN_URL, headers, body)
        if not resp.ok:
            raise GoogleError("token refresh", resp.status, resp.body)
        data = resp.json()
        await self.kv.put(
            access_token_key(email), data["access_token"], max(60, int(data.get("expires_in", 3600)) - 300)
        )
        return data["access_token"]


class GmailAuth:
    """Access tokens for one connected Gmail account."""

    def __init__(self, oauth: GoogleOAuth, email: str):
        self.oauth, self.email = oauth, email.lower()

    async def access_token(self) -> str:
        cached = await self.oauth.kv.get(access_token_key(self.email))
        return cached or await self.oauth._refresh(self.email)


class StaticToken:
    """A fresh access token from a code exchange, before we know whose account it is."""

    def __init__(self, token: str):
        self.token = token

    async def access_token(self) -> str:
        return self.token


class GmailClient:
    """``MailSource`` for one label (the one your existing Jago filter applies)."""

    def __init__(self, http: Http, auth: GmailAuth | StaticToken, label_id: str, topic: str):
        self.http, self.auth, self.label_id, self.topic = http, auth, label_id, topic

    async def _get(self, path: str, params: dict[str, Any] | None = None) -> Any:
        url = f"{GMAIL}/{path}" + ("?" + urlencode(params, doseq=True) if params else "")
        resp = await self.http.request("GET", url, {"authorization": "Bearer " + await self.auth.access_token()})
        if not resp.ok:
            raise GoogleError(f"Gmail GET {path.split('?')[0].split('/')[0]}", resp.status, resp.body)
        return resp.json()

    async def profile_email(self) -> str:
        return (await self._get("profile"))["emailAddress"]

    async def label_id_for(self, name: str) -> str | None:
        labels = (await self._get("labels")).get("labels", [])
        for label in labels:
            if label["name"].lower() == name.lower() or label["id"] == name:
                return label["id"]
        return None

    async def watch(self) -> tuple[str, datetime]:
        body = json.dumps({"topicName": self.topic, "labelIds": [self.label_id], "labelFilterBehavior": "include"})
        resp = await self.http.request(
            "POST",
            f"{GMAIL}/watch",
            {"authorization": "Bearer " + await self.auth.access_token(), "content-type": "application/json"},
            body,
        )
        if not resp.ok:
            raise GoogleError("Gmail watch", resp.status, resp.body)
        data = resp.json()
        return str(data["historyId"]), datetime.fromtimestamp(int(data["expiration"]) / 1000, timezone.utc)

    async def changed_message_ids(self, start_history_id: str) -> tuple[list[str], str] | None:
        ids: list[str] = []
        latest = start_history_id
        page = None
        for _ in range(3):  # a few pages is plenty between two syncs
            params = {
                "startHistoryId": start_history_id,
                "labelId": self.label_id,
                "historyTypes": "messageAdded",
                "maxResults": 100,
            }
            if page:
                params["pageToken"] = page
            try:
                data = await self._get("history", params)
            except GoogleError as e:
                if e.status == 404:  # history id too old: caller falls back to a recent-mail scan
                    return None
                raise
            for h in data.get("history", []):
                for added in h.get("messagesAdded", []):
                    mid = added["message"]["id"]
                    if mid not in ids:
                        ids.append(mid)
            latest = str(data.get("historyId", latest))
            page = data.get("nextPageToken")
            if not page:
                break
        return ids, latest

    async def recent_message_ids(self, days: int) -> list[str]:
        data = await self._get(
            "messages", {"labelIds": self.label_id, "q": f"newer_than:{days}d", "maxResults": 50}
        )
        return [m["id"] for m in data.get("messages", [])][::-1]  # oldest first

    async def raw_message(self, message_id: str) -> bytes:
        data = await self._get(f"messages/{quote(message_id, safe='')}", {"format": "raw"})
        return base64.urlsafe_b64decode(data["raw"] + "=" * (-len(data["raw"]) % 4))
