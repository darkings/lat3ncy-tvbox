#!/usr/bin/env python3
"""持久化直播源与单条流状态注册表（SQLite，独立于点播 sources.db）。

负责双层自动淘汰与抗抖动宽容：
1. live_upstream_sources：上游 M3U/TXT 列表源级生命周期（active -> cooldown -> retired）
2. live_stream_routes：单条直播流线路级生命周期（verified -> grace -> dead / banned）
"""

from __future__ import annotations

import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

from ponyo_source_manager.core.common import DATA_DIR

DEFAULT_REGISTRY_DB = DATA_DIR / "live_registry.db"


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _iso(dt: datetime | None = None) -> str:
    return (dt or _utc_now()).isoformat()


def _parse_iso(raw: str | None) -> datetime | None:
    if not raw:
        return None
    try:
        dt = datetime.fromisoformat(raw.replace("Z", "+00:00"))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        return dt.astimezone(timezone.utc)
    except ValueError:
        return None


class LiveRegistry:
    """Thread-safe SQLite registry for live upstream lists and stream routes."""

    def __init__(self, db_path: str | Path = DEFAULT_REGISTRY_DB):
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_schema()

    def _connect(self) -> sqlite3.Connection:
        con = sqlite3.connect(str(self.db_path), timeout=15)
        con.row_factory = sqlite3.Row
        return con

    def _init_schema(self) -> None:
        con = self._connect()
        try:
            con.execute("PRAGMA journal_mode=WAL")
            con.executescript(
                """
                CREATE TABLE IF NOT EXISTS live_upstream_sources (
                    canonical_url TEXT PRIMARY KEY,
                    url TEXT NOT NULL,
                    key TEXT NOT NULL,
                    name TEXT NOT NULL,
                    origin TEXT NOT NULL DEFAULT 'builtin',
                    status TEXT NOT NULL DEFAULT 'active',
                    pinned INTEGER NOT NULL DEFAULT 0,
                    consec_fetch_fails INTEGER NOT NULL DEFAULT 0,
                    consec_zero_yield INTEGER NOT NULL DEFAULT 0,
                    last_target_routes INTEGER NOT NULL DEFAULT 0,
                    last_verified_count INTEGER NOT NULL DEFAULT 0,
                    total_runs INTEGER NOT NULL DEFAULT 0,
                    yield_score REAL NOT NULL DEFAULT 0.0,
                    cooldown_until TEXT,
                    updated_at TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS live_stream_routes (
                    channel TEXT NOT NULL,
                    url TEXT NOT NULL,
                    source_key TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'verified',
                    consec_fail INTEGER NOT NULL DEFAULT 0,
                    last_ok_at TEXT,
                    latency_ms INTEGER NOT NULL DEFAULT 9999,
                    res_tier INTEGER NOT NULL DEFAULT 2000,
                    res_label TEXT NOT NULL DEFAULT '720p',
                    official_cdn INTEGER NOT NULL DEFAULT 0,
                    ban_reason TEXT,
                    skip_until TEXT,
                    updated_at TEXT NOT NULL,
                    PRIMARY KEY (channel, url)
                );
                """
            )
            con.commit()
        finally:
            con.close()

    # ---------- Upstream sources ----------

    def upsert_source(
        self,
        *,
        canonical_url: str,
        url: str,
        key: str,
        name: str,
        origin: str = "builtin",
        pinned: bool = False,
    ) -> None:
        now = _iso()
        con = self._connect()
        try:
            row = con.execute(
                "SELECT status, pinned FROM live_upstream_sources WHERE canonical_url = ?",
                (canonical_url,),
            ).fetchone()
            if row is None:
                con.execute(
                    """
                    INSERT INTO live_upstream_sources
                    (canonical_url, url, key, name, origin, status, pinned, updated_at)
                    VALUES (?, ?, ?, ?, ?, 'active', ?, ?)
                    """,
                    (canonical_url, url, key, name, origin, 1 if pinned else 0, now),
                )
            else:
                new_pinned = 1 if (pinned or row["pinned"]) else 0
                new_status = row["status"]
                if pinned and new_status == "retired":
                    new_status = "active"
                con.execute(
                    """
                    UPDATE live_upstream_sources
                    SET url = ?, key = ?, name = ?, pinned = ?, status = ?, updated_at = ?
                    WHERE canonical_url = ?
                    """,
                    (url, key, name, new_pinned, new_status, now, canonical_url),
                )
            con.commit()
        finally:
            con.close()

    def recheck_expired_cooldowns(self) -> int:
        """Promote cooldown sources whose cooldown_until has elapsed back to active for re-probing."""
        now = _utc_now()
        promoted = 0
        con = self._connect()
        try:
            rows = con.execute(
                "SELECT canonical_url, cooldown_until FROM live_upstream_sources WHERE status = 'cooldown'"
            ).fetchall()
            for row in rows:
                until = _parse_iso(row["cooldown_until"])
                if until is None or until <= now:
                    con.execute(
                        "UPDATE live_upstream_sources SET status = 'active', updated_at = ? WHERE canonical_url = ?",
                        (_iso(now), row["canonical_url"]),
                    )
                    promoted += 1
            con.commit()
        finally:
            con.close()
        return promoted

    def list_active_sources(self) -> list[dict[str, Any]]:
        self.recheck_expired_cooldowns()
        con = self._connect()
        try:
            rows = con.execute(
                """
                SELECT canonical_url, url, key, name, origin, pinned, yield_score,
                       last_verified_count, consec_fetch_fails, consec_zero_yield
                FROM live_upstream_sources
                WHERE status = 'active'
                ORDER BY pinned DESC, yield_score DESC, last_verified_count DESC, updated_at DESC
                """
            ).fetchall()
            return [dict(r) for r in rows]
        finally:
            con.close()

    def record_fetch_result(
        self,
        canonical_url: str,
        *,
        ok: bool,
        target_routes_found: int = 0,
        min_target_routes: int = 5,
        max_fetch_fails: int = 3,
        cooldown_days: int = 7,
    ) -> str:
        """Record fetch health. Empty shells (< min_target_routes) count as fetch failure."""
        healthy = bool(ok and target_routes_found >= min_target_routes)
        now = _utc_now()
        con = self._connect()
        try:
            row = con.execute(
                """
                SELECT status, pinned, consec_fetch_fails, cooldown_until
                FROM live_upstream_sources WHERE canonical_url = ?
                """,
                (canonical_url,),
            ).fetchone()
            if row is None:
                return "missing"
            pinned = bool(row["pinned"])
            fails = 0 if healthy else int(row["consec_fetch_fails"]) + 1
            status = row["status"]
            cooldown_until = row["cooldown_until"]
            if healthy:
                status = "active"
                cooldown_until = None
            elif fails >= max_fetch_fails:
                if row["cooldown_until"] and not pinned:
                    status = "retired"
                    cooldown_until = None
                else:
                    status = "cooldown"
                    cooldown_until = _iso(now + timedelta(days=cooldown_days))
            con.execute(
                """
                UPDATE live_upstream_sources
                SET consec_fetch_fails = ?, consec_zero_yield = CASE WHEN ? THEN 0 ELSE consec_zero_yield END,
                    last_target_routes = ?, status = ?, cooldown_until = ?, updated_at = ?
                WHERE canonical_url = ?
                """,
                (fails, 1 if healthy else 0, int(target_routes_found), status, cooldown_until, _iso(now), canonical_url),
            )
            con.commit()
            return status
        finally:
            con.close()

    def record_yield_result(
        self,
        canonical_url: str,
        *,
        verified_count: int,
        max_zero_yield: int = 5,
    ) -> str:
        now = _utc_now()
        con = self._connect()
        try:
            row = con.execute(
                """
                SELECT status, pinned, consec_zero_yield, total_runs, yield_score
                FROM live_upstream_sources WHERE canonical_url = ?
                """,
                (canonical_url,),
            ).fetchone()
            if row is None:
                return "missing"
            pinned = bool(row["pinned"])
            total_runs = int(row["total_runs"]) + 1
            zero_streak = 0 if verified_count > 0 else int(row["consec_zero_yield"]) + 1
            prev_score = float(row["yield_score"])
            yield_score = round(prev_score * 0.6 + float(verified_count) * 0.4, 3)
            status = row["status"]
            if zero_streak >= max_zero_yield and not pinned:
                status = "retired"
            con.execute(
                """
                UPDATE live_upstream_sources
                SET consec_zero_yield = ?, last_verified_count = ?, total_runs = ?,
                    yield_score = ?, status = ?, updated_at = ?
                WHERE canonical_url = ?
                """,
                (zero_streak, int(verified_count), total_runs, yield_score, status, _iso(now), canonical_url),
            )
            con.commit()
            return status
        finally:
            con.close()

    # ---------- Stream routes ----------

    def get_cached_good_routes(self, channel: str, *, grace_hours: int = 36) -> list[dict[str, Any]]:
        cutoff = _utc_now() - timedelta(hours=max(1, grace_hours))
        con = self._connect()
        try:
            rows = con.execute(
                """
                SELECT channel, url, source_key, status, consec_fail, last_ok_at,
                       latency_ms, res_tier, res_label, official_cdn
                FROM live_stream_routes
                WHERE channel = ? AND status IN ('verified', 'grace')
                  AND last_ok_at IS NOT NULL AND TRIM(last_ok_at) <> ''
                ORDER BY
                    CASE status WHEN 'verified' THEN 0 ELSE 1 END,
                    official_cdn DESC,
                    latency_ms ASC
                """,
                (channel,),
            ).fetchall()
            out = []
            for row in rows:
                last_ok = _parse_iso(row["last_ok_at"])
                if last_ok is None or last_ok < cutoff:
                    continue
                out.append(dict(row))
            return out
        finally:
            con.close()

    def get_banned_or_dead_urls(self, channel: str) -> set[str]:
        now = _utc_now()
        con = self._connect()
        try:
            rows = con.execute(
                "SELECT url, status, skip_until FROM live_stream_routes "
                "WHERE channel = ? AND status IN ('banned', 'dead')",
                (channel,),
            ).fetchall()
            blocked: set[str] = set()
            for row in rows:
                if row["status"] == "banned":
                    blocked.add(str(row["url"]))
                else:
                    until = _parse_iso(row["skip_until"])
                    if until is None or until > now:
                        blocked.add(str(row["url"]))
            return blocked
        finally:
            con.close()

    def is_banned_or_dead(self, channel: str, url: str) -> bool:
        now = _utc_now()
        con = self._connect()
        try:
            row = con.execute(
                "SELECT status, skip_until FROM live_stream_routes WHERE channel = ? AND url = ?",
                (channel, url),
            ).fetchone()
            if row is None:
                return False
            if row["status"] == "banned":
                return True
            if row["status"] == "dead":
                until = _parse_iso(row["skip_until"])
                return until is None or until > now
            return False
        finally:
            con.close()

    def record_route_ok(
        self,
        channel: str,
        url: str,
        *,
        source_key: str = "",
        latency_ms: int = 9999,
        res_tier: int = 2000,
        res_label: str = "720p",
        official_cdn: bool = False,
    ) -> None:
        now_s = _iso()
        con = self._connect()
        try:
            con.execute(
                """
                INSERT INTO live_stream_routes
                (channel, url, source_key, status, consec_fail, last_ok_at,
                 latency_ms, res_tier, res_label, official_cdn, ban_reason, skip_until, updated_at)
                VALUES (?, ?, ?, 'verified', 0, ?, ?, ?, ?, ?, NULL, NULL, ?)
                ON CONFLICT(channel, url) DO UPDATE SET
                    source_key = CASE WHEN excluded.source_key != '' THEN excluded.source_key ELSE live_stream_routes.source_key END,
                    status = 'verified',
                    consec_fail = 0,
                    last_ok_at = excluded.last_ok_at,
                    latency_ms = excluded.latency_ms,
                    res_tier = excluded.res_tier,
                    res_label = excluded.res_label,
                    official_cdn = excluded.official_cdn,
                    ban_reason = NULL,
                    skip_until = NULL,
                    updated_at = excluded.updated_at
                """,
                (
                    channel, url, source_key, now_s, int(latency_ms),
                    int(res_tier), res_label, 1 if official_cdn else 0, now_s,
                ),
            )
            con.commit()
        finally:
            con.close()

    def record_route_fail(
        self,
        channel: str,
        url: str,
        *,
        source_key: str = "",
        max_consec_fails: int = 3,
        dead_skip_days: int = 7,
        allow_probation: bool = False,
    ) -> str:
        now = _utc_now()
        con = self._connect()
        try:
            row = con.execute(
                "SELECT status, consec_fail, last_ok_at FROM live_stream_routes WHERE channel = ? AND url = ?",
                (channel, url),
            ).fetchone()
            if row is None:
                if allow_probation and max_consec_fails > 1:
                    con.execute(
                        """
                        INSERT INTO live_stream_routes
                        (channel, url, source_key, status, consec_fail, skip_until, updated_at)
                        VALUES (?, ?, ?, 'grace', 1, NULL, ?)
                        ON CONFLICT(channel, url) DO NOTHING
                        """,
                        (channel, url, source_key or "", _iso(now)),
                    )
                    con.commit()
                    return "grace"
                skip_until = _iso(now + timedelta(days=dead_skip_days))
                con.execute(
                    """
                    INSERT INTO live_stream_routes
                    (channel, url, source_key, status, consec_fail, skip_until, updated_at)
                    VALUES (?, ?, ?, 'dead', 1, ?, ?)
                    ON CONFLICT(channel, url) DO NOTHING
                    """,
                    (channel, url, source_key or "", skip_until, _iso(now)),
                )
                con.commit()
                return "dead"
            if row["status"] == "banned":
                return "banned"
            fails = int(row["consec_fail"]) + 1
            if fails >= max_consec_fails:
                new_status = "dead"
                skip_until = _iso(now + timedelta(days=dead_skip_days))
            elif row["last_ok_at"] or (allow_probation and fails == 1):
                new_status = "grace"
                skip_until = None
            else:
                new_status = "dead"
                skip_until = _iso(now + timedelta(days=dead_skip_days))
            con.execute(
                """
                UPDATE live_stream_routes
                SET status = ?, consec_fail = ?, skip_until = ?, updated_at = ?
                WHERE channel = ? AND url = ?
                """,
                (new_status, fails, skip_until, _iso(now), channel, url),
            )
            con.commit()
            return new_status
        finally:
            con.close()

    def ban_route(self, channel: str, url: str, reason: str) -> None:
        now_s = _iso()
        con = self._connect()
        try:
            con.execute(
                """
                INSERT INTO live_stream_routes
                (channel, url, status, consec_fail, ban_reason, updated_at)
                VALUES (?, ?, 'banned', 99, ?, ?)
                ON CONFLICT(channel, url) DO UPDATE SET
                    status = 'banned',
                    ban_reason = excluded.ban_reason,
                    updated_at = excluded.updated_at
                """,
                (channel, url, reason[:200], now_s),
            )
            con.commit()
        finally:
            con.close()

    def summary(self) -> dict[str, Any]:
        con = self._connect()
        try:
            src_counts = dict(
                con.execute(
                    "SELECT status, COUNT(*) FROM live_upstream_sources GROUP BY status"
                ).fetchall()
            )
            rt_counts = dict(
                con.execute(
                    "SELECT status, COUNT(*) FROM live_stream_routes GROUP BY status"
                ).fetchall()
            )
            return {"sources": src_counts, "routes": rt_counts}
        finally:
            con.close()
