#!/usr/bin/env python3
"""统一 SQLite 连接、UTC 时间窗口与历史数据清理工具。

约定：
- 所有写入连接统一开启 WAL、synchronous=NORMAL、busy_timeout=60000、foreign_keys=ON。
- 应用层统一写入带 'T' 的 UTC ISO-8601 时间戳；SQL 过滤时禁止与 SQLite
  datetime('now', ...)（带空格 ' '）做字符串比较（ASCII 'T' > ' ' 会造成边界漂移），
  应统一使用本模块生成的 utc_cutoff_iso(...) 绑定参数。
"""

from __future__ import annotations

import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path

DEFAULT_BUSY_TIMEOUT_MS = 60_000
DEFAULT_CONNECT_TIMEOUT_S = 60.0


def utc_now_iso() -> str:
    """返回当前 UTC 时间的 ISO-8601 字符串。"""
    return datetime.now(timezone.utc).isoformat()


def utc_cutoff_iso(*, days: float = 0, hours: float = 0, minutes: float = 0) -> str:
    """返回相对当前 UTC 时间往前偏移后的 ISO-8601 字符串。"""
    return (
        datetime.now(timezone.utc)
        - timedelta(days=days, hours=hours, minutes=minutes)
    ).isoformat()


def connect(
    db_path: str | Path,
    *,
    readonly: bool = False,
    timeout: float = DEFAULT_CONNECT_TIMEOUT_S,
    busy_timeout_ms: int = DEFAULT_BUSY_TIMEOUT_MS,
) -> sqlite3.Connection:
    """打开配置好并发与外键约束的 SQLite 连接。"""
    path = Path(db_path)
    if readonly:
        con = sqlite3.connect(
            f"file:{path}?mode=ro", uri=True, timeout=timeout
        )
        try:
            con.execute(f"PRAGMA busy_timeout={int(busy_timeout_ms)}")
        except sqlite3.Error:
            pass
        return con

    path.parent.mkdir(parents=True, exist_ok=True)
    con = sqlite3.connect(str(path), timeout=timeout)
    con.execute(f"PRAGMA busy_timeout={int(busy_timeout_ms)}")
    con.execute("PRAGMA journal_mode=WAL")
    con.execute("PRAGMA synchronous=NORMAL")
    con.execute("PRAGMA foreign_keys=ON")
    return con


def _table_exists(con: sqlite3.Connection, table_name: str) -> bool:
    return (
        con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
            (table_name,),
        ).fetchone()
        is not None
    )


def prune_old_history(
    con: sqlite3.Connection,
    *,
    retention_days: int = 14,
    batch_size: int = 50_000,
    dry_run: bool = False,
    vacuum: bool = False,
) -> dict[str, int]:
    """按保留天数分批清理过期探测、评分与冗余历史证据，可选执行 VACUUM。

    score_snapshot 始终保留每个 fingerprint 的最新一条记录；
    candidate_version 始终保留每个 (upstream_id, fingerprint) 的最新一条记录；
    security_finding 仅清理超过 max(retention_days, 30) 天且已被更新扫描替代或属于 deny 源的旧记录。
    """
    cutoff = utc_cutoff_iso(days=retention_days)
    sec_cutoff = utc_cutoff_iso(days=max(retention_days, 30))
    deleted: dict[str, int] = {}

    time_tables = [
        ("conn_probe", "probed_at"),
        ("drpy_test_result", "tested_at"),
        ("media_probe", "probed_at"),
        ("maccms_probe_result", "probed_at"),
    ]
    for table, col in time_tables:
        if not _table_exists(con, table):
            continue
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM {table} WHERE {col} < ?", (cutoff,)
            ).fetchone()[0]
            deleted[table] = int(cnt)
            continue
        total = 0
        while True:
            cur = con.execute(
                f"DELETE FROM {table} WHERE rowid IN ("
                f"  SELECT rowid FROM {table} WHERE {col} < ? LIMIT ?"
                f")",
                (cutoff, batch_size),
            )
            con.commit()
            n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
            total += n
            if n < batch_size:
                break
        deleted[table] = total

    if _table_exists(con, "score_snapshot"):
        where_sql = (
            "scored_at < ? AND id NOT IN ("
            "  SELECT MAX(id) FROM score_snapshot GROUP BY fingerprint"
            ")"
        )
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM score_snapshot WHERE {where_sql}", (cutoff,)
            ).fetchone()[0]
            deleted["score_snapshot"] = int(cnt)
        else:
            total = 0
            while True:
                cur = con.execute(
                    "DELETE FROM score_snapshot WHERE id IN ("
                    "  SELECT id FROM score_snapshot "
                    f"  WHERE {where_sql} LIMIT ?"
                    ")",
                    (cutoff, batch_size),
                )
                con.commit()
                n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
                total += n
                if n < batch_size:
                    break
            deleted["score_snapshot"] = total

        ss_cols = {
            r[1] for r in con.execute("PRAGMA table_info(score_snapshot)").fetchall()
        }
        if (
            {"total_score", "hard_pass"} <= ss_cols
            and _table_exists(con, "list_state")
            and _table_exists(con, "conn_probe")
            and _table_exists(con, "media_probe")
            and _table_exists(con, "drpy_test_result")
        ):
            zombie_where = (
                "total_score = 0 AND hard_pass = 0 "
                "AND fingerprint NOT IN (SELECT fingerprint FROM list_state WHERE state = 'allow') "
                "AND fingerprint NOT IN (SELECT DISTINCT fingerprint FROM conn_probe) "
                "AND fingerprint NOT IN (SELECT DISTINCT fingerprint FROM media_probe) "
                "AND fingerprint NOT IN (SELECT DISTINCT fingerprint FROM drpy_test_result)"
            )
            if dry_run:
                z_cnt = con.execute(
                    f"SELECT COUNT(*) FROM score_snapshot WHERE {zombie_where}"
                ).fetchone()[0]
                deleted["score_snapshot"] = deleted.get("score_snapshot", 0) + int(z_cnt)
            else:
                z_total = 0
                while True:
                    cur = con.execute(
                        "DELETE FROM score_snapshot WHERE id IN ("
                        f"  SELECT id FROM score_snapshot WHERE {zombie_where} LIMIT ?"
                        ")",
                        (batch_size,),
                    )
                    con.commit()
                    n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
                    z_total += n
                    if n < batch_size:
                        break
                deleted["score_snapshot"] = deleted.get("score_snapshot", 0) + z_total

    if _table_exists(con, "candidate_version"):
        has_list_state_cv = _table_exists(con, "list_state")
        deny_cv_clause = (
            " OR EXISTS (SELECT 1 FROM list_state ls "
            "   WHERE ls.fingerprint = candidate_version.fingerprint AND ls.state = 'deny')"
            if has_list_state_cv
            else ""
        )
        where_sql = (
            "discovered_at < ? AND ("
            "  id NOT IN (SELECT MAX(id) FROM candidate_version GROUP BY upstream_id, fingerprint)"
            f"{deny_cv_clause})"
        )
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM candidate_version WHERE {where_sql}", (cutoff,)
            ).fetchone()[0]
            deleted["candidate_version"] = int(cnt)
        else:
            total = 0
            while True:
                cur = con.execute(
                    "DELETE FROM candidate_version WHERE id IN ("
                    "  SELECT id FROM candidate_version "
                    f"  WHERE {where_sql} LIMIT ?"
                    ")",
                    (cutoff, batch_size),
                )
                con.commit()
                n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
                total += n
                if n < batch_size:
                    break
            deleted["candidate_version"] = total

    if _table_exists(con, "security_finding"):
        has_list_state = _table_exists(con, "list_state")
        deny_clause = (
            " OR EXISTS (SELECT 1 FROM list_state ls "
            "   WHERE ls.fingerprint = security_finding.fingerprint AND ls.state = 'deny')"
            if has_list_state
            else ""
        )
        where_sql = (
            "scanned_at < ? AND ("
            "  id NOT IN (SELECT MAX(id) FROM security_finding GROUP BY fingerprint, target_url)"
            f"{deny_clause})"
        )
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM security_finding WHERE {where_sql}", (sec_cutoff,)
            ).fetchone()[0]
            deleted["security_finding"] = int(cnt)
        else:
            total = 0
            while True:
                cur = con.execute(
                    "DELETE FROM security_finding WHERE id IN ("
                    "  SELECT id FROM security_finding "
                    f"  WHERE {where_sql} LIMIT ?"
                    ")",
                    (sec_cutoff, batch_size),
                )
                con.commit()
                n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
                total += n
                if n < batch_size:
                    break
            deleted["security_finding"] = total

    if _table_exists(con, "dependency_asset_evidence"):
        has_list_state = _table_exists(con, "list_state")
        deny_dep_clause = (
            " OR EXISTS (SELECT 1 FROM list_state ls "
            "   WHERE ls.fingerprint = dependency_asset_evidence.fingerprint AND ls.state = 'deny')"
            if has_list_state
            else ""
        )
        where_sql = (
            "COALESCE(scanned_at, last_seen_at, first_seen_at) < ? AND ("
            "  id NOT IN (SELECT MAX(id) FROM dependency_asset_evidence GROUP BY fingerprint, effective_url)"
            f"{deny_dep_clause})"
        )
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM dependency_asset_evidence WHERE {where_sql}",
                (cutoff,),
            ).fetchone()[0]
            deleted["dependency_asset_evidence"] = int(cnt)
        else:
            total = 0
            while True:
                cur = con.execute(
                    "DELETE FROM dependency_asset_evidence WHERE id IN ("
                    "  SELECT id FROM dependency_asset_evidence "
                    f"  WHERE {where_sql} LIMIT ?"
                    ")",
                    (cutoff, batch_size),
                )
                con.commit()
                n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
                total += n
                if n < batch_size:
                    break
            deleted["dependency_asset_evidence"] = total

    total_deleted = sum(deleted.values())
    if vacuum and not dry_run and total_deleted > 0:
        try:
            con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        except sqlite3.OperationalError:
            pass
        con.execute("VACUUM")

    return deleted
