#!/usr/bin/env python3
"""Backfill list_state='deny' for legacy adult sources already present in sources.db."""

from __future__ import annotations

import argparse
import json
import sqlite3
from datetime import datetime, timezone
from pathlib import Path

from ponyo_source_manager.core.common import DATA_DIR
from ponyo_source_manager.core.source_filters import is_adult_source


def cleanup_adult_sources(
    db_path: str | Path,
    *,
    dry_run: bool = False,
    now: str | None = None,
) -> dict:
    ts = now or datetime.now(timezone.utc).isoformat()
    con = sqlite3.connect(str(db_path))
    try:
        rows = con.execute(
            "SELECT DISTINCT n.fingerprint, COALESCE(r.name, ''), COALESCE(r.api, ''), "
            "COALESCE(ls.state, 'candidate') "
            "FROM norm_source n "
            "JOIN raw_source r ON r.id = n.raw_id "
            "LEFT JOIN list_state ls ON ls.fingerprint = n.fingerprint"
        ).fetchall()
        to_deny: dict[str, str] = {}
        previously_allow = 0
        for fp, name, api, state in rows:
            if state == "deny":
                continue
            if is_adult_source(str(name), str(api)):
                to_deny[str(fp)] = str(name)
                if state == "allow":
                    previously_allow += 1

        if to_deny and not dry_run:
            con.executemany(
                "INSERT OR REPLACE INTO list_state(fingerprint, state, reason, updated_at) "
                "VALUES(?, 'deny', 'adult_backfill', ?)",
                [(fp, ts) for fp in to_deny],
            )
            con.commit()

        return {
            "scanned": len(rows),
            "marked_deny": len(to_deny),
            "previously_allow": previously_allow,
            "dry_run": dry_run,
            "samples": list(to_deny.values())[:10],
        }
    finally:
        con.close()


def main() -> None:
    p = argparse.ArgumentParser(description="回填历史成人源为 deny")
    p.add_argument("--db", default=str(DATA_DIR / "sources.db"))
    p.add_argument("--dry-run", action="store_true")
    args = p.parse_args()
    print(json.dumps(cleanup_adult_sources(args.db, dry_run=args.dry_run), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
