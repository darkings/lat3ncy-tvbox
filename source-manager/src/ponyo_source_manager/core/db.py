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
    retention_days: int = 7,
    batch_size: int = 50_000,
    dry_run: bool = False,
    vacuum: bool = False,
) -> dict[str, int]:
    """按保留天数分批清理过期探测、评分与冗余历史证据，可选执行 VACUUM。

    score_snapshot 始终保留每个 fingerprint 的最新一条记录；
    candidate_version 始终保留每个 (upstream_id, fingerprint) 的最新一条记录；
    security_finding 仅清理超过 max(retention_days, 14) 天且已被更新扫描替代或属于 deny 源的旧记录。
    """
    cutoff = utc_cutoff_iso(days=retention_days)
    sec_cutoff = utc_cutoff_iso(days=max(retention_days, 14))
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
        cand_cutoff = (
            datetime.now(timezone.utc) - timedelta(days=min(int(retention_days), 7))
        ).isoformat()
        has_list_state_ss = _table_exists(con, "list_state")
        if has_list_state_ss:
            where_sql = (
                "(EXISTS (SELECT 1 FROM list_state ls "
                "    WHERE ls.fingerprint = score_snapshot.fingerprint AND ls.state = 'deny') "
                "  AND (scored_at < ? OR id NOT IN (SELECT MAX(id) FROM score_snapshot GROUP BY fingerprint))) "
                "OR (id NOT IN (SELECT MAX(id) FROM score_snapshot GROUP BY fingerprint) AND ("
                "  (scored_at < ? AND NOT EXISTS (SELECT 1 FROM list_state ls "
                "    WHERE ls.fingerprint = score_snapshot.fingerprint AND ls.state = 'allow')) "
                "  OR scored_at < ?"
                "))"
            )
            params: tuple = (cutoff, cand_cutoff, cutoff)
        else:
            where_sql = (
                "scored_at < ? AND "
                "id NOT IN (SELECT MAX(id) FROM score_snapshot GROUP BY fingerprint)"
            )
            params = (cutoff,)
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM score_snapshot WHERE {where_sql}", params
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
                    (*params, batch_size),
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
        has_norm_source = _table_exists(con, "norm_source")
        has_norm_rows = has_norm_source and (
            con.execute("SELECT 1 FROM norm_source LIMIT 1").fetchone() is not None
        )
        sf_cols = {
            r[1] for r in con.execute("PRAGMA table_info(security_finding)").fetchall()
        }
        group_cols = (
            "fingerprint, target_url, rule_id"
            if "rule_id" in sf_cols
            else "fingerprint, target_url"
        )
        latest_sql = (
            f"SELECT MAX(id) FROM security_finding GROUP BY {group_cols}"
        )
        clauses = [
            f"(scanned_at < ? AND id NOT IN ({latest_sql}))"
        ]
        sec_params_list: list = [sec_cutoff]
        if has_list_state:
            clauses.append(
                "(EXISTS (SELECT 1 FROM list_state ls "
                "    WHERE ls.fingerprint = security_finding.fingerprint AND ls.state = 'deny') "
                f"  AND (scanned_at < ? OR id NOT IN ({latest_sql})))"
            )
            sec_params_list.append(sec_cutoff)
            clauses.append(
                "(scanned_at < ? AND NOT EXISTS (SELECT 1 FROM list_state ls "
                "    WHERE ls.fingerprint = security_finding.fingerprint AND ls.state = 'allow'))"
            )
            sec_params_list.append(sec_cutoff)
        if has_norm_rows:
            clauses.append(
                "NOT EXISTS (SELECT 1 FROM norm_source n WHERE n.fingerprint = security_finding.fingerprint)"
            )
        where_sql = " OR ".join(clauses)
        sec_params = tuple(sec_params_list)
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM security_finding WHERE {where_sql}", sec_params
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
                    (*sec_params, batch_size),
                )
                con.commit()
                n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
                total += n
                if n < batch_size:
                    break
            deleted["security_finding"] = total

    if _table_exists(con, "dependency_edge") and _table_exists(con, "upstream_resource"):
        where_sql = "parent_resource_id NOT IN (SELECT id FROM upstream_resource)"
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM dependency_edge WHERE {where_sql}"
            ).fetchone()[0]
            deleted["dependency_edge"] = int(cnt)
        else:
            total = 0
            while True:
                cur = con.execute(
                    "DELETE FROM dependency_edge WHERE id IN ("
                    f"  SELECT id FROM dependency_edge WHERE {where_sql} LIMIT ?"
                    ")",
                    (batch_size,),
                )
                con.commit()
                n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
                total += n
                if n < batch_size:
                    break
            deleted["dependency_edge"] = total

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

    # Extra historical tables (minimum 30 days retention to preserve audit/observability)
    audit_cutoff = (
        datetime.now(timezone.utc) - timedelta(days=max(int(retention_days), 30))
    ).isoformat()
    extra_prune_specs = (
        ("audit_log", "acted_at"),
        ("discovery_batch", "COALESCE(finished_at, started_at)"),
        ("drpy_run", "COALESCE(finished_at, started_at)"),
        ("promotion_log", "acted_at"),
        ("health_snapshot", "captured_at"),
        ("url_fetch_state", "last_attempt_at"),
        ("url_fetch_backoff", "last_attempt_at"),
    )
    for tbl, time_expr in extra_prune_specs:
        if not _table_exists(con, tbl):
            continue
        tbl_cols = {
            r[1] for r in con.execute(f"PRAGMA table_info({tbl})").fetchall()
        }
        # Only prune if all referenced columns exist on this schema version
        req_cols = [c.strip() for c in time_expr.replace("COALESCE(", "").replace(")", "").split(",")]
        if not all(c in tbl_cols for c in req_cols):
            continue
        where_sql = f"{time_expr} IS NOT NULL AND {time_expr} < ?"
        if dry_run:
            cnt = con.execute(
                f"SELECT COUNT(*) FROM {tbl} WHERE {where_sql}",
                (audit_cutoff,),
            ).fetchone()[0]
            deleted[tbl] = int(cnt)
        else:
            total = 0
            has_id = "id" in tbl_cols
            while True:
                if has_id:
                    cur = con.execute(
                        f"DELETE FROM {tbl} WHERE id IN ("
                        f"  SELECT id FROM {tbl} WHERE {where_sql} LIMIT ?"
                        ")",
                        (audit_cutoff, batch_size),
                    )
                else:
                    cur = con.execute(
                        f"DELETE FROM {tbl} WHERE rowid IN ("
                        f"  SELECT rowid FROM {tbl} WHERE {where_sql} LIMIT ?"
                        ")",
                        (audit_cutoff, batch_size),
                    )
                con.commit()
                n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else 0
                total += n
                if n < batch_size:
                    break
            deleted[tbl] = total

    total_deleted = sum(deleted.values())
    if vacuum and not dry_run and total_deleted > 0:
        try:
            con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        except sqlite3.OperationalError:
            pass
        con.execute("VACUUM")

    return deleted


HOT_INDEX_STATEMENTS = (
    "CREATE INDEX IF NOT EXISTS idx_conn_probe_fp_at ON conn_probe(fingerprint, probed_at)",
    "CREATE INDEX IF NOT EXISTS idx_conn_probe_at ON conn_probe(probed_at)",
    "CREATE INDEX IF NOT EXISTS idx_raw_source_site_key ON raw_source(site_key)",
    "CREATE INDEX IF NOT EXISTS idx_raw_source_type_api ON raw_source(type, api)",
    "CREATE INDEX IF NOT EXISTS idx_score_snapshot_at ON score_snapshot(scored_at)",
    "CREATE INDEX IF NOT EXISTS idx_drpy_test_fp_ver_at ON drpy_test_result(fingerprint, adapter_version, tested_at)",
    "CREATE INDEX IF NOT EXISTS idx_maccms_probe_at_id ON maccms_probe_result(probed_at, id)",
    "CREATE INDEX IF NOT EXISTS idx_list_state_state ON list_state(state)",
    "CREATE INDEX IF NOT EXISTS idx_norm_source_raw_id ON norm_source(raw_id)",
    "CREATE INDEX IF NOT EXISTS idx_media_probe_at ON media_probe(probed_at)",
    "CREATE INDEX IF NOT EXISTS idx_candidate_version_at ON candidate_version(discovered_at)",
    "CREATE INDEX IF NOT EXISTS idx_security_finding_at ON security_finding(scanned_at)",
)

REDUNDANT_INDEXES = (
    "idx_score_snapshot_fp_id",
)


def ensure_hot_indexes(con: sqlite3.Connection) -> list[str]:
    """Idempotently drop redundant indexes and create missing hot-path indexes on existing tables."""
    for old_idx in REDUNDANT_INDEXES:
        try:
            con.execute(f"DROP INDEX IF EXISTS {old_idx}")
        except sqlite3.OperationalError:
            continue
    existing_tables = {
        r[0]
        for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
    }
    created: list[str] = []
    for stmt in HOT_INDEX_STATEMENTS:
        # Extract target table name after " ON "
        try:
            tbl = stmt.split(" ON ", 1)[1].split("(", 1)[0].strip()
        except Exception:
            continue
        if tbl not in existing_tables:
            continue
        try:
            con.execute(stmt)
            created.append(stmt.split("IF NOT EXISTS ", 1)[1].split(" ON ", 1)[0].strip())
        except sqlite3.OperationalError:
            continue
    con.commit()
    return created


def cleanup_old_reports(
    report_dir: str | Path,
    *,
    keep_days: int = 14,
    keep_latest: int = 30,
    dry_run: bool = False,
) -> int:
    """删除超过 keep_days 天且超出最近 keep_latest 份的历史报告文件。"""
    import time as _time

    target = Path(report_dir)
    if not target.is_dir():
        return 0
    files = [p for p in target.iterdir() if p.is_file()]
    files.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    cutoff_ts = _time.time() - max(1, int(keep_days)) * 86400
    removed = 0
    for idx, path in enumerate(files):
        if idx < keep_latest:
            continue
        try:
            if path.stat().st_mtime < cutoff_ts:
                if not dry_run:
                    path.unlink(missing_ok=True)
                removed += 1
        except OSError:
            continue
    return removed


def cleanup_expired_jar_files(
    con: sqlite3.Connection,
    jar_dir: str | Path,
    *,
    dry_run: bool = False,
) -> dict[str, int]:
    """Delete unreferenced expired/rejected {sha256}.jar files under jar_dir."""
    import json as _json
    import re as _re

    target_dir = Path(jar_dir)
    if not target_dir.is_dir():
        return {"scanned": 0, "removed": 0, "freed_bytes": 0}
    has_tbl = _table_exists(con, "dependency_asset_approval")
    if not has_tbl:
        return {"scanned": 0, "removed": 0, "freed_bytes": 0}

    now_iso = utc_now_iso()
    protected: set[str] = set()
    map_path = target_dir / "custom_jar_map.json"
    if map_path.is_file():
        try:
            m = _json.loads(map_path.read_text(encoding="utf-8"))
            if isinstance(m, dict):
                for v in m.values():
                    if isinstance(v, dict) and v.get("sha256"):
                        protected.add(str(v["sha256"]).lower())
        except Exception:
            pass

    active_shas = {
        str(r[0]).lower()
        for r in con.execute(
            "SELECT content_sha256 FROM dependency_asset_approval "
            "WHERE asset_type='jar' AND status='approved' AND expires_at IS NOT NULL AND expires_at > ?",
            (now_iso,),
        ).fetchall()
        if r[0]
    }
    sha_re = _re.compile(r"^[0-9a-f]{64}$")
    scanned = 0
    removed = 0
    freed = 0
    for f in target_dir.glob("*.jar"):
        stem = f.stem.lower()
        if not sha_re.fullmatch(stem):
            continue  # Never touch spider.jar or named assets
        scanned += 1
        if stem in active_shas or stem in protected:
            continue
        size = f.stat().st_size
        if not dry_run:
            try:
                f.unlink()
                removed += 1
                freed += size
            except OSError:
                continue
        else:
            removed += 1
            freed += size
    return {"scanned": scanned, "removed": removed, "freed_bytes": freed}


if __name__ == "__main__":
    import argparse
    import json

    parser = argparse.ArgumentParser(description="Ponyo source DB maintenance CLI")
    parser.add_argument("--db", default="data/sources.db")
    parser.add_argument("--prune", action="store_true")
    parser.add_argument("--retention-days", type=int, default=14)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--vacuum", action="store_true")
    args = parser.parse_args()
    if args.prune:
        from ponyo_source_manager.core.common import DATA_DIR

        con = connect(args.db)
        try:
            indexes = ensure_hot_indexes(con)
            res = prune_old_history(
                con,
                retention_days=args.retention_days,
                dry_run=args.dry_run,
                vacuum=args.vacuum,
            )
            jar_cleanup = cleanup_expired_jar_files(
                con,
                DATA_DIR / "approved-assets" / "jar",
                dry_run=args.dry_run,
            )
            print(
                json.dumps(
                    {"pruned": res, "indexes": indexes, "jar_cleanup": jar_cleanup},
                    ensure_ascii=False,
                )
            )
        finally:
            con.close()
