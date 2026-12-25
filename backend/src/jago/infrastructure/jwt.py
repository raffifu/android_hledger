"""RS256 JWTs from Google: the OIDC token Pub/Sub attaches to each Gmail push, and the ID token of a sign-in.

Phones don't use JWTs: after signing in they send their own random token (see ``AuthService.redeem``).

The RSA maths goes through the ``Crypto`` port (WebCrypto in the Worker), and the
public keys are cached in KV for as long as Google's Cache-Control allows.
"""

from __future__ import annotations

import base64
import json
import re
from dataclasses import dataclass
from typing import Any

from ..application.ports import Clock, Crypto, Http, KeyValue

GOOGLE_JWKS = "https://www.googleapis.com/oauth2/v3/certs"


class InvalidToken(Exception):
    pass


def b64url_decode(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def b64url_encode(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def split_token(token: str) -> tuple[dict[str, Any], dict[str, Any], bytes, bytes]:
    try:
        h, p, s = token.split(".")
        header = json.loads(b64url_decode(h))
        payload = json.loads(b64url_decode(p))
        return header, payload, f"{h}.{p}".encode(), b64url_decode(s)
    except (ValueError, json.JSONDecodeError) as e:
        raise InvalidToken("malformed token") from e


@dataclass
class JwksCache:
    http: Http
    kv: KeyValue
    clock: Clock

    async def keys(self, url: str, refresh: bool = False) -> dict[str, dict[str, Any]]:
        cache_key = "jwks:" + url
        if not refresh:
            cached = await self.kv.get(cache_key)
            if cached:
                return json.loads(cached)
        resp = await self.http.request("GET", url)
        if not resp.ok:
            raise InvalidToken(f"could not fetch signing keys ({resp.status})")
        keys = {k["kid"]: k for k in resp.json().get("keys", [])}
        m = re.search(r"max-age=(\d+)", resp.headers.get("cache-control", ""))
        ttl = max(60, min(int(m.group(1)) if m else 3600, 6 * 3600))  # KV needs >= 60 s
        await self.kv.put(cache_key, json.dumps(keys), ttl)
        return keys


class TokenVerifier:
    def __init__(self, crypto: Crypto, jwks: JwksCache, clock: Clock, leeway_seconds: int = 60):
        self.crypto, self.jwks, self.clock, self.leeway = crypto, jwks, clock, leeway_seconds

    async def verify(self, token: str, jwks_url: str, issuers: set[str], audience: str) -> dict[str, Any]:
        header, payload, signed, signature = split_token(token)
        if header.get("alg") != "RS256":
            raise InvalidToken("unexpected algorithm")
        kid = header.get("kid")
        keys = await self.jwks.keys(jwks_url)
        if kid not in keys:  # Google rotated its keys since we cached them
            keys = await self.jwks.keys(jwks_url, refresh=True)
        if kid not in keys:
            raise InvalidToken("unknown signing key")
        if not await self.crypto.verify_rs256(keys[kid], signed, signature):
            raise InvalidToken("bad signature")

        now = self.clock.now().timestamp()
        if payload.get("iss") not in issuers:
            raise InvalidToken("wrong issuer")
        aud = payload.get("aud")
        if audience not in (aud if isinstance(aud, list) else [aud]):
            raise InvalidToken("wrong audience")
        if float(payload.get("exp", 0)) < now - self.leeway:
            raise InvalidToken("expired")
        if float(payload.get("iat", now)) > now + self.leeway:
            raise InvalidToken("issued in the future")
        return payload

    async def google_id_token(self, token: str, client_id: str) -> dict[str, Any]:
        """The ID token from Google's code exchange: signed by Google, for this client, with a verified email."""
        claims = await self.verify(token, GOOGLE_JWKS, {"https://accounts.google.com", "accounts.google.com"}, client_id)
        if not claims.get("sub") or not claims.get("email") or claims.get("email_verified") is not True:
            raise InvalidToken("Google didn't confirm this account's email address")
        return claims

    async def pubsub_push(self, token: str, audience: str, service_account: str) -> dict[str, Any]:
        claims = await self.verify(token, GOOGLE_JWKS, {"https://accounts.google.com", "accounts.google.com"}, audience)
        if claims.get("email") != service_account or not claims.get("email_verified"):
            raise InvalidToken("push not from the expected service account")
        return claims
