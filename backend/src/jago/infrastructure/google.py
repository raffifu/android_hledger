"""Google APIs over plain HTTPS: OAuth for Gmail and the Gmail API.

No Google SDK: the Worker only needs a handful of REST calls, and each one counts toward
the free plan's 50 subrequests per invocation.
"""

from __future__ import annotations

import base64
import json
from datetime import datetime, timezone
from typing import Any
from urllib.parse import quote, urlencode

from ..application.ports import Http, KeyValue

TOKEN_URL = "https://oauth2.googleapis.com/token"
AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
GMAIL = "https://gmail.googleapis.com/gmail/v1/users/me"
GMAIL_SCOPE = "https://www.googleapis.com/auth/gmail.readonly"

REFRESH_TOKEN_KEY = "gmail:refresh_token"
ACCESS_TOKEN_KEY = "gmail:access_token"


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


def _form(data: dict[str, str]) -> tuple[dict[str, str], str]:
    return {"content-type": "application/x-www-form-urlencoded"}, urlencode(data)


class GoogleOAuth:
    """Authorization-code flow for one Gmail account, with the refresh token kept in KV."""

    def __init__(self, http: Http, kv: KeyValue, client_id: str, client_secret: str, redirect_uri: str):
        self.http, self.kv = http, kv
        self.client_id, self.client_secret, self.redirect_uri = client_id, client_secret, redirect_uri

    def consent_url(self, state: str, login_hint: str | None = None) -> str:
        params = {
            "client_id": self.client_id,
            "redirect_uri": self.redirect_uri,
            "response_type": "code",
            "scope": GMAIL_SCOPE,
            "access_type": "offline",
            "prompt": "consent",  # always return a refresh token
            "include_granted_scopes": "false",
            "state": state,
        }
        if login_hint:
            params["login_hint"] = login_hint
        return AUTH_URL + "?" + urlencode(params)

    async def exchange_code(self, code: str) -> None:
        headers, body = _form(
            {
                "code": code,
                "client_id": self.client_id,
                "client_secret": self.client_secret,
                "redirect_uri": self.redirect_uri,
                "grant_type": "authorization_code",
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
        await self.kv.put(REFRESH_TOKEN_KEY, data["refresh_token"])
        await self.kv.put(ACCESS_TOKEN_KEY, data["access_token"], max(60, int(data.get("expires_in", 3600)) - 300))

    async def access_token(self) -> str:
        cached = await self.kv.get(ACCESS_TOKEN_KEY)
        if cached:
            return cached
        refresh = await self.kv.get(REFRESH_TOKEN_KEY)
        if not refresh:
            raise GoogleError("Gmail is not connected yet", 401)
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
        await self.kv.put(ACCESS_TOKEN_KEY, data["access_token"], max(60, int(data.get("expires_in", 3600)) - 300))
        return data["access_token"]


class GmailClient:
    """``MailSource`` for one label (the one your existing Jago filter applies)."""

    def __init__(self, http: Http, oauth: GoogleOAuth, label_id: str, topic: str):
        self.http, self.oauth, self.label_id, self.topic = http, oauth, label_id, topic

    async def _get(self, path: str, params: dict[str, Any] | None = None) -> Any:
        url = f"{GMAIL}/{path}" + ("?" + urlencode(params, doseq=True) if params else "")
        resp = await self.http.request("GET", url, {"authorization": "Bearer " + await self.oauth.access_token()})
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
            {"authorization": "Bearer " + await self.oauth.access_token(), "content-type": "application/json"},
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
