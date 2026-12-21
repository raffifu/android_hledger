"""Plain-Python adapters for tests and local runs: sqlite3, in-memory KV and blobs."""

from __future__ import annotations

import sqlite3
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

MIGRATIONS = Path(__file__).resolve().parents[3] / "migrations"


class SqliteDatabase:
    def __init__(self, path: str = ":memory:", migrate: bool = True):
        self.conn = sqlite3.connect(path, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA foreign_keys = ON")
        if migrate:
            for f in sorted(MIGRATIONS.glob("*.sql")):
                self.conn.executescript(f.read_text())

    async def query(self, sql: str, params: tuple = ()) -> list[dict[str, Any]]:
        return [dict(r) for r in self.conn.execute(sql, params).fetchall()]

    async def execute(self, sql: str, params: tuple = ()) -> int:
        cur = self.conn.execute(sql, params)
        self.conn.commit()
        return cur.rowcount

    async def batch(self, statements: list[tuple[str, tuple]]) -> None:
        with self.conn:
            for sql, params in statements:
                self.conn.execute(sql, params)


class MemoryKV:
    def __init__(self, clock=None):
        self.data: dict[str, tuple[str, datetime | None]] = {}
        self.clock = clock

    def _now(self) -> datetime:
        return self.clock.now() if self.clock else datetime.now(timezone.utc)

    async def get(self, key: str) -> str | None:
        item = self.data.get(key)
        if item is None:
            return None
        value, expires = item
        if expires and expires <= self._now():
            del self.data[key]
            return None
        return value

    async def put(self, key: str, value: str, ttl_seconds: int | None = None) -> None:
        from datetime import timedelta

        expires = self._now() + timedelta(seconds=ttl_seconds) if ttl_seconds else None
        self.data[key] = (value, expires)

    async def delete(self, key: str) -> None:
        self.data.pop(key, None)


class MemoryBlobs:
    def __init__(self):
        self.data: dict[str, bytes] = {}

    async def put(self, key: str, data: bytes, content_type: str = "application/octet-stream") -> None:
        self.data[key] = data

    async def get(self, key: str) -> bytes | None:
        return self.data.get(key)


class FixedClock:
    def __init__(self, now: datetime):
        self.current = now

    def now(self) -> datetime:
        return self.current


class SystemClock:
    def now(self) -> datetime:
        return datetime.now(timezone.utc)
