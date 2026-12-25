#!/usr/bin/env python3
"""指纹分组去重：每组选 primary，写 dedup_group + reports/dedupe-report.json。"""
from __future__ import annotations

import argparse
import json
import sqlite3
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

from ponyo_source_manager.core.common import PONYO_HOME as HERE
from ponyo_source_manager.core.source_filters import canonical_api_key


def _load(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def _table_exists(con: sqlite3.Connection, table_name: str) -> bool:
    return (
        con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
            (table_name,),
        ).fetchone()
        is not None
    )


def run_dedupe(db_path, policy_path, report_path) -> dict:
    policy = _load(policy_path)
    vrank = policy.get("verdict_rank", {})
    con = sqlite3.connect(str(db_path))
    con.row_factory = sqlite3.Row
    try:
        has_list_state = _table_exists(con, "list_state")
        state_select = "COALESCE(ls.state, 'candidate') AS list_state" if has_list_state else "'candidate' AS list_state"
        state_join = "LEFT JOIN list_state ls ON ls.fingerprint = n.fingerprint" if has_list_state else ""
        rows = con.execute(f"""
            SELECT n.id AS norm_id, n.fingerprint AS fp, n.required_urls AS req,
                   r.id AS raw_id, r.name AS name, r.site_key AS site_key,
                   r.type AS raw_type, r.api AS raw_api,
                   h.verdict AS verdict, nm.new_name AS new_name,
                   {state_select}
            FROM norm_source n
            JOIN raw_source r ON n.raw_id = r.id
            LEFT JOIN health_snapshot h
              ON h.id = (
                SELECT h2.id FROM health_snapshot h2
                WHERE h2.site_key = r.site_key
                ORDER BY h2.id DESC LIMIT 1
              )
            LEFT JOIN name_map nm ON nm.site_key = r.site_key
            {state_join}
        """).fetchall()

        latest_scores: dict[str, float] = {}
        if _table_exists(con, "score_snapshot"):
            try:
                for fp_s, total_s in con.execute(
                    "SELECT fingerprint, total_score FROM score_snapshot "
                    "WHERE id IN (SELECT MAX(id) FROM score_snapshot GROUP BY fingerprint)"
                ).fetchall():
                    latest_scores[str(fp_s)] = float(total_s or 0.0)
            except sqlite3.OperationalError:
                pass

        groups = defaultdict(list)
        for row in rows:
            raw_type = str(row["raw_type"]).strip() if row["raw_type"] is not None else ""
            raw_api = str(row["raw_api"] or "").strip()
            if raw_type in ("0", "1") and raw_api.lower().startswith(("http://", "https://")):
                ckey = canonical_api_key(raw_api)
                group_key = f"api:{ckey}" if ckey else f"fp:{row['fp']}"
            else:
                group_key = f"fp:{row['fp']}"
            groups[group_key].append(row)

        def sort_key(row):
            allow_rank = 0 if row["list_state"] == "allow" else 1
            score_rank = -latest_scores.get(str(row["fp"]), 0.0)
            rank = vrank.get(row["verdict"], 99)
            try:
                req_len = len(json.loads(row["req"] or "[]"))
            except json.JSONDecodeError:
                req_len = 999
            has_new = 0 if (row["new_name"]) else 1
            return (allow_rank, score_rank, rank, req_len, has_new, row["raw_id"])

        # 读取旧的 dedup_group 记录用于主源切换审计 (A21)
        old_primaries = {}
        try:
            for r in con.execute("SELECT fingerprint, primary_raw_id FROM dedup_group").fetchall():
                old_primaries[r["fingerprint"]] = r["primary_raw_id"]
        except Exception:
            pass

        con.execute("DELETE FROM dedup_group")
        details = []
        now_str = datetime.now(timezone.utc).isoformat()
        used_fps: set[str] = set()
        for _gkey, members in groups.items():
            ordered = sorted(members, key=sort_key)
            primary = ordered[0]
            fp = primary["fp"]
            if fp in used_fps:
                # 极少数情况下同一 fp 出现在多个 canonical key 下，避免 PK 冲突
                continue
            used_fps.add(fp)
            member_ids = [m["norm_id"] for m in members]

            old_primary_id = old_primaries.get(fp)
            if old_primary_id and old_primary_id != primary["raw_id"]:
                con.execute(
                    "INSERT INTO audit_log (entity_type, entity_id, action, old_value, new_value, reason, acted_at) "
                    "VALUES ('dedup_group', ?, 'primary_switch', ?, ?, ?, ?)",
                    (fp, str(old_primary_id), str(primary["raw_id"]), f"verdict={primary['verdict']} sort_rank_switch", now_str)
                )

            con.execute(
                "INSERT INTO dedup_group(fingerprint,member_count,primary_raw_id,member_ids)"
                " VALUES(?,?,?,?)",
                (fp, len(members), primary["raw_id"], json.dumps(member_ids)))
            details.append({
                "fingerprint": fp,
                "member_count": len(members),
                "primary_raw_id": primary["raw_id"],
                "primary_name": primary["name"],
                "members": [m["name"] for m in members],
                "members_ids": member_ids,
                "reason": f"verdict={primary['verdict']} req={sort_key(primary)[3]}",
            })
        con.commit()

    finally:
        con.close()

    details.sort(key=lambda d: (-d["member_count"], d["primary_name"] or ""))
    total = len(rows)
    result = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "total": total,
        "groups": len(groups),
        "duplicates": total - len(groups),
        "details": details,
    }
    Path(report_path).parent.mkdir(parents=True, exist_ok=True)
    Path(report_path).write_text(
        json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    return {"total": total, "groups": len(groups), "duplicates": total - len(groups)}


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--db", default=str(HERE / "data" / "sources.db"))
    p.add_argument("--policy", default=str(HERE / "config" / "policy.json"))
    p.add_argument("--report", default=str(HERE / "reports" / "dedupe-report.json"))
    args = p.parse_args()
    result = run_dedupe(args.db, args.policy, args.report)
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
