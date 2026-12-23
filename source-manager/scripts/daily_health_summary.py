#!/usr/bin/env python3
"""Generate a daily pipeline health & HD promotion funnel summary JSON."""

from __future__ import annotations

import argparse
import json
import shutil
import sqlite3
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from ponyo_source_manager.core.alerts import send_webhook_alert
from ponyo_source_manager.core.common import DATA_DIR, REPORT_DIR


def build_health_summary(db_path: str | Path) -> dict[str, Any]:
    now = datetime.now(timezone.utc).isoformat()
    con = sqlite3.connect(str(db_path))
    try:
        list_states = dict(
            con.execute(
                "SELECT state, COUNT(*) FROM list_state GROUP BY state"
            ).fetchall()
        )
        total_raw = con.execute("SELECT COUNT(*) FROM raw_source").fetchone()[0]

        media_tiers: dict[str, int] = {}
        hd_fps = 0
        fhd_fps = 0
        uhd_fps = 0
        try:
            media_tiers = dict(
                con.execute(
                    "SELECT COALESCE(quality_tier, 'unknown'), COUNT(*) "
                    "FROM media_probe WHERE success = 1 GROUP BY 1"
                ).fetchall()
            )
            hd_fps = con.execute(
                "SELECT COUNT(DISTINCT fingerprint) FROM media_probe "
                "WHERE success = 1 AND quality_tier IN ('hd','fhd','uhd')"
            ).fetchone()[0]
            fhd_fps = con.execute(
                "SELECT COUNT(DISTINCT fingerprint) FROM media_probe "
                "WHERE success = 1 AND quality_tier IN ('fhd','uhd')"
            ).fetchone()[0]
            uhd_fps = con.execute(
                "SELECT COUNT(DISTINCT fingerprint) FROM media_probe "
                "WHERE success = 1 AND quality_tier = 'uhd'"
            ).fetchone()[0]
        except sqlite3.OperationalError:
            pass

        hard_pass_fps = 0
        latest_scored = 0
        try:
            row = con.execute(
                "SELECT COUNT(*), SUM(CASE WHEN hard_pass = 1 THEN 1 ELSE 0 END) FROM ("
                "  SELECT fingerprint, hard_pass, "
                "         ROW_NUMBER() OVER(PARTITION BY fingerprint ORDER BY scored_at DESC) rn "
                "  FROM score_snapshot"
                ") WHERE rn = 1"
            ).fetchone()
            latest_scored = int(row[0] or 0)
            hard_pass_fps = int(row[1] or 0)
        except sqlite3.OperationalError:
            pass

        adapters: dict[str, dict[str, Any]] = {}
        ad_suspected_count = 0
        try:
            for adapter, total, ok in con.execute(
                "SELECT COALESCE(adapter_version, 'legacy'), COUNT(*), "
                "SUM(CASE WHEN success = 1 THEN 1 ELSE 0 END) "
                "FROM drpy_test_result GROUP BY 1"
            ).fetchall():
                ok_i = int(ok or 0)
                total_i = int(total or 0)
                adapters[str(adapter)] = {
                    "total": total_i,
                    "ok": ok_i,
                    "pass_rate": round(ok_i / total_i, 4) if total_i else 0.0,
                }
            ad_suspected_count = con.execute(
                "SELECT COUNT(*) FROM drpy_test_result "
                "WHERE test_type = 'playback' AND evidence_json LIKE '%\"ad_suspected\": true%'"
            ).fetchone()[0]
        except sqlite3.OperationalError:
            pass

        return {
            "generated_at": now,
            "total_raw_sources": int(total_raw),
            "list_states": list_states,
            "funnel": {
                "latest_scored": latest_scored,
                "hard_pass": hard_pass_fps,
                "allow": int(list_states.get("allow", 0)),
            },
            "media_quality": {
                "tiers": media_tiers,
                "distinct_hd_plus": int(hd_fps),
                "distinct_fhd_plus": int(fhd_fps),
                "distinct_uhd": int(uhd_fps),
            },
            "ad_suspected_playback_rows": int(ad_suspected_count),
            "adapters": adapters,
        }
    finally:
        con.close()


def check_health_alerts(
    summary: dict[str, Any],
    *,
    min_allow: int = 5,
    max_disk_pct: float = 85.0,
    disk_path: str | Path = "/",
    alert_fn=send_webhook_alert,
) -> list[str]:
    """Emit webhook alerts if allow pool drops too low or disk nears capacity."""
    issues: list[str] = []
    allow_count = int((summary.get("funnel") or {}).get("allow", 0))
    if allow_count < min_allow:
        issues.append(f"allow 源数量过低: {allow_count} < {min_allow}")
    try:
        usage = shutil.disk_usage(str(disk_path))
        if usage.total > 0:
            pct = (usage.used / usage.total) * 100.0
            if pct >= max_disk_pct:
                issues.append(f"磁盘使用率过高 ({disk_path}): {pct:.1f}% >= {max_disk_pct:.1f}%")
    except OSError:
        pass
    if issues and alert_fn is not None:
        alert_fn("Ponyo 源管理健康告警", "\n".join(issues), level="warning")
    return issues


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--db", default=str(DATA_DIR / "sources.db"))
    p.add_argument("--output", default=str(REPORT_DIR / "daily-health-summary.json"))
    p.add_argument("--alert", action="store_true")
    p.add_argument("--min-allow", type=int, default=5)
    p.add_argument("--max-disk-pct", type=float, default=85.0)
    args = p.parse_args()
    summary = build_health_summary(args.db)
    out = Path(args.output)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.alert:
        check_health_alerts(summary, min_allow=args.min_allow, max_disk_pct=args.max_disk_pct)
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
