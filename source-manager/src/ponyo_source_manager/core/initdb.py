#!/usr/bin/env python3
"""建库与迁移：支持按版本进行 Schema 迁移、WAL 并发与逐语句事务回滚。"""
from __future__ import annotations

import argparse
import sqlite3
from pathlib import Path

from ponyo_source_manager.core.common import CODE_DIR, DATA_DIR
from ponyo_source_manager.core.db import connect

MIGRATIONS_DIR = CODE_DIR / "db" / "migrations"


def _split_sql_statements(sql_content: str) -> list[str]:
    """按 SQLite 完整语句切分，避免 executescript 隐式提交吞掉失败后的语句。"""
    statements: list[str] = []
    buf: list[str] = []
    for line in sql_content.splitlines(keepends=True):
        stripped = line.strip()
        if not buf and (not stripped or stripped.startswith("--")):
            continue
        buf.append(line)
        chunk = "".join(buf)
        if sqlite3.complete_statement(chunk):
            stmt = chunk.strip()
            if stmt and stmt != ";":
                statements.append(stmt)
            buf = []
    tail = "".join(buf).strip()
    if tail and not all(
        not l.strip() or l.strip().startswith("--") for l in tail.splitlines()
    ):
        statements.append(tail)
    return statements


def _apply_migration(con: sqlite3.Connection, version: int, path: Path) -> None:
    sql_content = path.read_text(encoding="utf-8")
    statements = _split_sql_statements(sql_content)
    con.execute("BEGIN")
    try:
        for stmt in statements:
            try:
                con.execute(stmt)
            except sqlite3.OperationalError as e:
                if "duplicate column name" in str(e).lower():
                    # 仅跳过已存在的单个 ALTER TABLE ADD COLUMN 语句，继续执行后续语句
                    print(f"Skipping already-applied column in {path.name}: {e}")
                    continue
                raise
        con.execute("INSERT INTO schema_version (version) VALUES (?)", (version,))
        con.commit()
    except Exception as e:
        con.rollback()
        print(f"Migration {path.name} failed: {e}")
        raise


def init_db(db_path: str, reset: bool = False) -> None:
    path = Path(db_path)
    if reset and path.exists():
        path.unlink()
        for suffix in ("-wal", "-shm"):
            sidecar = Path(str(path) + suffix)
            if sidecar.exists():
                sidecar.unlink()
    path.parent.mkdir(parents=True, exist_ok=True)

    con = connect(path)
    try:
        version_row = con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='schema_version'"
        ).fetchone()
        if not version_row:
            con.execute(
                "CREATE TABLE schema_version ("
                "version INT PRIMARY KEY, "
                "updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)"
            )
            has_norm = con.execute(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='norm_source'"
            ).fetchone()
            if has_norm:
                con.execute("INSERT INTO schema_version (version) VALUES (1)")
            else:
                con.execute("INSERT INTO schema_version (version) VALUES (0)")
            con.commit()

        current_version = (
            con.execute("SELECT MAX(version) FROM schema_version").fetchone()[0] or 0
        )

        if MIGRATIONS_DIR.exists():
            files = sorted(MIGRATIONS_DIR.glob("*.sql"))
            for f in files:
                try:
                    v = int(f.name.split("_")[0])
                except ValueError:
                    continue

                if v > current_version:
                    print(f"Applying migration: {f.name}")
                    _apply_migration(con, v, f)
                    current_version = v

        # 防御性确保 score_snapshot 存在时一定有 hard_pass 字段
        has_score = con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='score_snapshot'"
        ).fetchone()
        if has_score:
            cols = [
                r[1]
                for r in con.execute("PRAGMA table_info(score_snapshot)").fetchall()
            ]
            if "hard_pass" not in cols:
                con.execute(
                    "ALTER TABLE score_snapshot ADD COLUMN hard_pass INT DEFAULT 0"
                )
                con.commit()

        # media_probe 时长门禁字段幂等补齐
        has_media_probe = con.execute(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='media_probe'"
        ).fetchone()
        if has_media_probe:
            media_cols = {
                r[1] for r in con.execute("PRAGMA table_info(media_probe)").fetchall()
            }
            duration_columns = {
                "content_type": "TEXT NOT NULL DEFAULT 'unknown'",
                "min_duration_s": "REAL NOT NULL DEFAULT 30",
                "duration_pass": "INT NOT NULL DEFAULT 0",
                "duration_reason": "TEXT",
                "ffprobe_success": "INT NOT NULL DEFAULT 0",
            }
            for column, definition in duration_columns.items():
                if column not in media_cols:
                    con.execute(
                        f"ALTER TABLE media_probe ADD COLUMN {column} {definition}"
                    )
            con.execute(
                "CREATE INDEX IF NOT EXISTS idx_media_duration_gate "
                "ON media_probe(fingerprint, duration_pass, probed_at)"
            )
            con.commit()
    finally:
        con.close()


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--db", default=str(DATA_DIR / "sources.db"))
    p.add_argument("--reset", action="store_true")
    args = p.parse_args()
    init_db(args.db, reset=args.reset)
    print(f"initialized {args.db}")


if __name__ == "__main__":
    main()
