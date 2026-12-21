"""Cloudflare adapters: D1, KV, R2, outbound fetch and WebCrypto, via the Pyodide JS FFI.

Only imported inside the Worker. RSA runs in WebCrypto, so signature checks cost
native time instead of pure-Python big-integer maths.
"""

from __future__ import annotations

from typing import Any

from js import JSON, Object, Uint8Array, crypto  # type: ignore[import-not-found]
from pyodide.ffi import to_js  # type: ignore[import-not-found]
from workers import fetch  # type: ignore[import-not-found]

from ..application.ports import HttpResponse

_JS_NULL = JSON.parse("null")


def _js(value: Any) -> Any:
    return to_js(value, dict_converter=Object.fromEntries)


def _param(v: Any) -> Any:
    # D1 rejects `undefined`, which is what Python None becomes by default.
    if v is None:
        return _JS_NULL
    if isinstance(v, bool):
        return int(v)
    return v


def _rows(result: Any) -> list[dict[str, Any]]:
    rows = result.results
    if rows is None:
        return []
    return [dict(r) for r in rows.to_py()] if hasattr(rows, "to_py") else list(rows)


class D1Database:
    def __init__(self, binding: Any):
        self.db = binding

    def _stmt(self, sql: str, params: tuple) -> Any:
        stmt = self.db.prepare(sql)
        return stmt.bind(*[_param(p) for p in params]) if params else stmt

    async def query(self, sql: str, params: tuple = ()) -> list[dict[str, Any]]:
        return _rows(await self._stmt(sql, params).all())

    async def execute(self, sql: str, params: tuple = ()) -> int:
        result = await self._stmt(sql, params).run()
        return int(result.meta.changes or 0)

    async def batch(self, statements: list[tuple[str, tuple]]) -> None:
        if statements:
            await self.db.batch(_js([self._stmt(sql, params) for sql, params in statements]))


class KvStore:
    def __init__(self, binding: Any):
        self.kv = binding

    async def get(self, key: str) -> str | None:
        value = await self.kv.get(key)
        return None if value is None or value is _JS_NULL else str(value)

    async def put(self, key: str, value: str, ttl_seconds: int | None = None) -> None:
        if ttl_seconds:
            await self.kv.put(key, value, _js({"expirationTtl": max(60, int(ttl_seconds))}))
        else:
            await self.kv.put(key, value)

    async def delete(self, key: str) -> None:
        await self.kv.delete(key)


class R2Store:
    def __init__(self, binding: Any):
        self.bucket = binding

    async def put(self, key: str, data: bytes, content_type: str = "application/octet-stream") -> None:
        await self.bucket.put(key, _js(data), _js({"httpMetadata": {"contentType": content_type}}))

    async def get(self, key: str) -> bytes | None:
        obj = await self.bucket.get(key)
        if obj is None or obj is _JS_NULL:
            return None
        return (await obj.bytes()).to_bytes()


class FetchHttp:
    async def request(
        self, method: str, url: str, headers: dict[str, str] | None = None, body: bytes | str | None = None
    ) -> HttpResponse:
        kwargs: dict[str, Any] = {"method": method, "headers": headers or {}}
        if body is not None:
            kwargs["body"] = body if isinstance(body, str) else _js(body)
        resp = await fetch(url, **kwargs)
        data = await resp.bytes()
        raw = data.to_bytes() if hasattr(data, "to_bytes") else bytes(data)
        hdrs = {str(k).lower(): str(v) for k, v in dict(resp.headers).items()}
        return HttpResponse(int(resp.status), raw, hdrs)


_RSA = {"name": "RSASSA-PKCS1-v1_5", "hash": "SHA-256"}


def _pem_to_der(pem: str) -> bytes:
    import base64

    body = "".join(line for line in pem.strip().splitlines() if not line.startswith("-----"))
    return base64.b64decode(body)


class WebCrypto:
    def __init__(self) -> None:
        self._verify_keys: dict[str, Any] = {}
        self._sign_keys: dict[str, Any] = {}

    async def verify_rs256(self, jwk: dict[str, Any], data: bytes, signature: bytes) -> bool:
        kid = jwk.get("kid", jwk["n"][:16])
        key = self._verify_keys.get(kid)
        if key is None:
            public = {k: jwk[k] for k in ("kty", "n", "e")}
            key = await crypto.subtle.importKey("jwk", _js(public), _js(_RSA), False, _js(["verify"]))
            self._verify_keys[kid] = key
        return bool(await crypto.subtle.verify(_js(_RSA), key, Uint8Array.new(_js(signature)), Uint8Array.new(_js(data))))

    async def sign_rs256(self, private_key_pem: str, data: bytes) -> bytes:
        key = self._sign_keys.get(private_key_pem[-64:])
        if key is None:
            der = _pem_to_der(private_key_pem)
            key = await crypto.subtle.importKey("pkcs8", _js(der), _js(_RSA), False, _js(["sign"]))
            self._sign_keys[private_key_pem[-64:]] = key
        sig = await crypto.subtle.sign(_js(_RSA), key, _js(data))
        return Uint8Array.new(sig).to_bytes()
