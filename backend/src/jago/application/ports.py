"""Interfaces the application layer needs from the outside world.

Two sets of adapters implement them: Cloudflare ones (D1, KV, R2, ``fetch``, WebCrypto)
for the Worker, and plain-Python ones (sqlite3, dicts, ``cryptography``) for tests and
local runs.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from datetime import datetime
from typing import Any, Protocol


class Database(Protocol):
    async def query(self, sql: str, params: tuple = ()) -> list[dict[str, Any]]: ...

    async def execute(self, sql: str, params: tuple = ()) -> int:
        """Runs one statement and returns the number of changed rows."""

    async def batch(self, statements: list[tuple[str, tuple]]) -> None:
        """Runs the statements in one transaction."""


class KeyValue(Protocol):
    async def get(self, key: str) -> str | None: ...

    async def put(self, key: str, value: str, ttl_seconds: int | None = None) -> None: ...

    async def delete(self, key: str) -> None: ...


class BlobStore(Protocol):
    async def put(self, key: str, data: bytes, content_type: str = "application/octet-stream") -> None: ...

    async def get(self, key: str) -> bytes | None: ...


@dataclass
class HttpResponse:
    status: int
    body: bytes = b""
    headers: dict[str, str] = field(default_factory=dict)

    @property
    def ok(self) -> bool:
        return 200 <= self.status < 300

    def json(self) -> Any:
        return json.loads(self.body or b"null")


class Http(Protocol):
    async def request(
        self,
        method: str,
        url: str,
        headers: dict[str, str] | None = None,
        body: bytes | str | None = None,
    ) -> HttpResponse: ...


class Crypto(Protocol):
    async def verify_rs256(self, jwk: dict[str, Any], data: bytes, signature: bytes) -> bool: ...

    async def sign_rs256(self, private_key_pem: str, data: bytes) -> bytes: ...


class Clock(Protocol):
    def now(self) -> datetime: ...


class Notifier(Protocol):
    async def wake(self, endpoints: list[str]) -> list[str]:
        """Sends a content-free wake-up to each push endpoint; returns the endpoints that are gone."""


class MailSource(Protocol):
    """Read access to the owner's Gmail, limited to the Jago label."""

    async def changed_message_ids(self, start_history_id: str) -> tuple[list[str], str] | None:
        """New message ids since ``start_history_id`` and the latest history id.

        Returns None when the history id is too old and a full resync is needed.
        """

    async def recent_message_ids(self, days: int) -> list[str]: ...

    async def raw_message(self, message_id: str) -> bytes: ...

    async def watch(self) -> tuple[str, datetime]:
        """Starts or renews the Pub/Sub watch; returns (history id, expiry)."""
