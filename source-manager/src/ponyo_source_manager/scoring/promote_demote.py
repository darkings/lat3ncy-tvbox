#!/usr/bin/env python3
"""晋级/淘汰引擎：管理源从 candidate → allow → deny 的状态流转。

对应 PLAN §十 精选30的晋级和淘汰。

规则：
- 新源晋级：连续 3 天合格 + 至少 3 个不同时段 + 综合分高于当前正式源最低分
- 正式源淘汰：连续两时段失败 / 三天成功率<80% / 新增高危
- 防抖：每天最多替换 3 个
"""
from __future__ import annotations

import argparse
import json
import sqlite3
from datetime import datetime, timezone
from pathlib import Path

from ponyo_source_manager.core.common import PONYO_HOME as HERE
from ponyo_source_manager.core.db import connect as db_connect, utc_cutoff_iso
from ponyo_source_manager.core.source_filters import (
    canonical_api_key,
    is_adult_source,
    is_blocked_or_dead_api,
)

MAX_DAILY_CHANGES = 3
MIN_OBSERVATION_DAYS = 7
MIN_TIMESLOTS_PASSED = 3
DEMOTE_CONSECUTIVE_FAIL_TIMESLOTS = 3
DEMOTE_SUCCESS_RATE_THRESHOLD = 0.80
DEMOTE_SUCCESS_RATE_DAYS = 3
ALLOW_QUOTA = 30


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


def get_current_state(con: sqlite3.Connection, fp: str) -> str:
    row = con.execute(
        "SELECT state FROM list_state WHERE fingerprint=?", (fp,)).fetchone()
    return row[0] if row else "candidate"


def get_allow_count(con: sqlite3.Connection) -> int:
    row = con.execute(
        "SELECT COUNT(*) FROM list_state WHERE state='allow'").fetchone()
    return row[0] if row else 0


def get_daily_change_count(con: sqlite3.Connection, today: str) -> int:
    """今天已经执行的 allow 池晋级/淘汰/替换次数（swap 按 1 次变更计，排除 candidate->deny 清理）。"""
    row = con.execute(
        "SELECT COUNT(*) FROM promotion_log "
        "WHERE action IN ('promote','demote','swap') "
        "AND (old_state = 'allow' OR new_state = 'allow') "
        "AND acted_at >= ?",
        (today,)).fetchone()
    return row[0] if row else 0


def get_latest_scores(con: sqlite3.Connection, fp: str,
                      days: int = 7) -> list[dict]:
    rows = con.execute(
        "SELECT total_score, timeslot, scored_at, hard_pass FROM score_snapshot "
        "WHERE fingerprint=? AND scored_at >= ? "
        "ORDER BY scored_at DESC",
        (fp, utc_cutoff_iso(days=days))).fetchall()
    return [{"score": r[0], "timeslot": r[1], "scored_at": r[2], "hard_pass": r[3]} for r in rows]


def get_observation_days(con: sqlite3.Connection, fp: str) -> int:
    """计算源被观察的天数（取 score_snapshot 与 raw_source.first_seen_at 中更早的时间，避免裁剪重置）。"""
    timestamps: list[datetime] = []
    for sql in (
        "SELECT MIN(scored_at) FROM score_snapshot WHERE fingerprint=?",
        "SELECT MIN(r.first_seen_at) FROM norm_source n "
        "JOIN raw_source r ON r.id = n.raw_id WHERE n.fingerprint=?",
    ):
        try:
            row = con.execute(sql, (fp,)).fetchone()
        except sqlite3.OperationalError:
            continue
        if row and row[0]:
            try:
                dt = datetime.fromisoformat(str(row[0]).replace("Z", "+00:00"))
                if dt.tzinfo is None:
                    dt = dt.replace(tzinfo=timezone.utc)
                timestamps.append(dt)
            except ValueError:
                continue
    if not timestamps:
        return 0
    first = min(timestamps)
    now = datetime.now(timezone.utc)
    return max(0, (now - first).days)


def get_distinct_timeslots_passed(con: sqlite3.Connection, fp: str,
                                  days: int = 7) -> int:
    """近 N 天通过的不同连通性探测时段数（与 scorer 同口径：批次 MIN(ok)=1）。"""
    rows = con.execute(
        "SELECT DISTINCT timeslot FROM conn_probe "
        "WHERE fingerprint=? AND probed_at >= ? "
        "AND target_url NOT LIKE 'https://api.ponyo.fun/assets/%' "
        "GROUP BY timeslot, probed_at HAVING MIN(ok)=1",
        (fp, utc_cutoff_iso(days=days))).fetchall()
    return len({r[0] for r in rows if r[0]})


def get_allow_min_score(con: sqlite3.Connection) -> tuple[float, str]:
    """获取当前正式源的最低分和对应的指纹。"""
    row = con.execute(
        "SELECT MIN(s.total_score), s.fingerprint FROM score_snapshot s "
        "JOIN list_state ls ON s.fingerprint = ls.fingerprint "
        "WHERE ls.state = 'allow' "
        "AND s.scored_at = ("
        "  SELECT MAX(scored_at) FROM score_snapshot "
        "  WHERE fingerprint = s.fingerprint)").fetchone()
    if row and row[0] is not None:
        return row[0], row[1]
    return 0.0, ""


def get_consecutive_timeslot_failures(con: sqlite3.Connection, fp: str) -> int:
    """最近连续失败的批次数（与 scorer 同口径：按 probed_at 聚合 MIN(ok)）。"""
    rows = con.execute(
        "SELECT batch_ok FROM ("
        "SELECT probed_at, MIN(ok) AS batch_ok FROM conn_probe "
        "WHERE fingerprint=? "
        "AND target_url NOT LIKE 'https://api.ponyo.fun/assets/%' "
        "GROUP BY probed_at ORDER BY probed_at DESC LIMIT 10)",
        (fp,)).fetchall()
    count = 0
    for r in rows:
        if r[0] == 0:
            count += 1
        else:
            break
    return count


def get_recent_play_success_rate(con: sqlite3.Connection, fp: str,
                                 days: int = 3) -> float:
    from ponyo_source_manager.scoring.scorer import _logical_test_rows, _run_balanced_rate
    rows = _logical_test_rows(con, fp, ("playback",), days=days)
    if not rows:
        return 1.0  # 无数据不淘汰
    return float(_run_balanced_rate(rows).get("rate", 1.0))


def has_high_security_finding(con: sqlite3.Connection, fp: str) -> bool:
    row = con.execute(
        "SELECT COUNT(*) FROM security_finding "
        "WHERE fingerprint=? AND severity='high'",
        (fp,)).fetchone()
    return (row[0] or 0) > 0


def _source_meta(con: sqlite3.Connection, fp: str) -> tuple[str, str]:
    try:
        row = con.execute(
            "SELECT r.name, r.api FROM norm_source n "
            "JOIN raw_source r ON r.id = n.raw_id "
            "WHERE n.fingerprint=? LIMIT 1",
            (fp,),
        ).fetchone()
    except sqlite3.OperationalError:
        return "", ""
    if not row:
        return "", ""
    return str(row[0] or ""), str(row[1] or "")


def _allow_canonical_apis(con: sqlite3.Connection) -> set[str]:
    try:
        rows = con.execute(
            "SELECT r.api FROM list_state ls "
            "JOIN norm_source n ON n.fingerprint = ls.fingerprint "
            "JOIN raw_source r ON r.id = n.raw_id "
            "WHERE ls.state = 'allow'"
        ).fetchall()
    except sqlite3.OperationalError:
        return set()
    keys: set[str] = set()
    for (api,) in rows:
        api_s = str(api or "")
        if api_s.startswith(("http://", "https://")):
            ckey = canonical_api_key(api_s)
            if ckey:
                keys.add(ckey)
    return keys


def evaluate_promotion(con: sqlite3.Connection, fp: str) -> dict:
    """评估候选源是否应该晋级。"""
    state = get_current_state(con, fp)
    if state != "candidate":
        return {"action": "hold", "reason": f"state is {state}, not candidate"}

    src_name, src_api = _source_meta(con, fp)
    if is_adult_source(src_name, src_api):
        return {"action": "hold", "reason": "成人源禁止晋级"}
    if is_blocked_or_dead_api(src_api):
        return {"action": "hold", "reason": "失效/黑名单域名禁止晋级"}

    if src_api.startswith(("http://", "https://")):
        ckey = canonical_api_key(src_api)
        if ckey and ckey in _allow_canonical_apis(con):
            return {"action": "hold", "reason": f"同站点已存在正式源: {ckey}"}

    obs_days = get_observation_days(con, fp)
    if obs_days < MIN_OBSERVATION_DAYS:
        return {"action": "hold",
                "reason": f"观察天数 {obs_days} < {MIN_OBSERVATION_DAYS}"}

    timeslots = get_distinct_timeslots_passed(con, fp)
    if timeslots < MIN_TIMESLOTS_PASSED:
        return {"action": "hold",
                "reason": f"通过时段数 {timeslots} < {MIN_TIMESLOTS_PASSED}"}

    scores = get_latest_scores(con, fp)
    if not scores:
        return {"action": "hold", "reason": "无评分数据"}

    latest_score_obj = scores[0]
    if not latest_score_obj.get("hard_pass"):
        return {"action": "hold", "reason": "最新评分未通过硬性条件"}
        
    latest_score = latest_score_obj["score"]
    min_allow_score, min_allow_fp = get_allow_min_score(con)
    allow_count = get_allow_count(con)

    # 名额未满直接晋级（只要通过硬性条件）
    if allow_count >= ALLOW_QUOTA:
        if latest_score <= min_allow_score:
            return {"action": "hold",
                    "reason": f"分数 {latest_score} ≤ 正式源最低分 {min_allow_score}"}
        else:
            if has_high_security_finding(con, fp):
                return {"action": "hold", "reason": "存在高危安全发现"}
            return {"action": "swap", "target_fp": min_allow_fp,
                    "reason": f"分数 {latest_score} > 最低分 {min_allow_score}"}

    if has_high_security_finding(con, fp):
        return {"action": "hold", "reason": "存在高危安全发现"}

    return {
        "action": "promote",
        "reason": f"观察{obs_days}天, {timeslots}个时段, 分数{latest_score}",
    }


def evaluate_demotion(con: sqlite3.Connection, fp: str) -> dict:
    """评估正式源是否应该淘汰。"""
    state = get_current_state(con, fp)
    if state != "allow":
        return {"action": "hold", "reason": f"state is {state}, not allow"}

    # 高危安全发现 → 立即拉黑至 deny（不受日配额节流）
    if has_high_security_finding(con, fp):
        return {"action": "demote", "target_state": "deny", "security": True,
                "reason": "新增高危安全发现"}

    _src_name, _src_api = _source_meta(con, fp)
    if is_blocked_or_dead_api(_src_api):
        return {"action": "demote", "target_state": "deny",
                "reason": "命中失效/黑名单域名"}
    if is_adult_source(_src_name, _src_api):
        return {"action": "demote", "target_state": "deny",
                "reason": "命中成人内容过滤规则"}

    # 连续时段失败
    consec = get_consecutive_timeslot_failures(con, fp)
    if consec >= DEMOTE_CONSECUTIVE_FAIL_TIMESLOTS:
        return {"action": "demote",
                "reason": f"连续 {consec} 个时段失败"}

    # 三天播放成功率
    rate = get_recent_play_success_rate(con, fp, DEMOTE_SUCCESS_RATE_DAYS)
    if rate < DEMOTE_SUCCESS_RATE_THRESHOLD:
        return {"action": "demote",
                "reason": f"{DEMOTE_SUCCESS_RATE_DAYS}天播放成功率 {rate:.1%} < "
                          f"{DEMOTE_SUCCESS_RATE_THRESHOLD:.0%}"}

    return {"action": "hold", "reason": "正常运行"}


def _log_action(con: sqlite3.Connection, fp: str, action: str,
                old_state: str, new_state: str, reason: str,
                now: str) -> None:
    con.execute(
        "INSERT INTO promotion_log"
        "(fingerprint,action,old_state,new_state,reason,acted_at)"
        " VALUES(?,?,?,?,?,?)",
        (fp, action, old_state, new_state, reason, now))


def _set_state(con: sqlite3.Connection, fp: str, state: str,
               reason: str, now: str) -> None:
    con.execute(
        "INSERT OR REPLACE INTO list_state(fingerprint,state,reason,updated_at)"
        " VALUES(?,?,?,?)", (fp, state, reason, now))


def run_promote_demote(db_path: str, *, report_path: str | None = None,
                       now: str | None = None,
                       bootstrap: bool = False) -> dict:
    """执行一轮晋级/淘汰评估。

    bootstrap=True 时用于冷启动补齐正式池：当当前 allow 数量 < ALLOW_QUOTA，
    允许本轮一次性放宽晋级配额至 ALLOW_QUOTA - allow_count；日常定时任务保持 False。
    """
    now = now or _now()
    today = now[:10]  # YYYY-MM-DD
    con = db_connect(db_path)

    daily_changes = get_daily_change_count(con, today)
    remaining = MAX_DAILY_CHANGES - daily_changes
    if bootstrap:
        allow_count = get_allow_count(con)
        if allow_count < ALLOW_QUOTA:
            remaining = max(remaining, ALLOW_QUOTA - allow_count)

    total_fps = con.execute(
        "SELECT COUNT(DISTINCT fingerprint) FROM norm_source"
    ).fetchone()[0]

    actions = []
    just_demoted: set[str] = set()

    # 先评估淘汰（仅查 allow 源；高危安全淘汰直接入 deny 且不受日配额节流）
    allow_fps = [
        r[0]
        for r in con.execute("SELECT fingerprint FROM list_state WHERE state='allow'").fetchall()
    ]
    for fp in allow_fps:
        result = evaluate_demotion(con, fp)
        if result["action"] == "demote":
            is_sec = bool(result.get("security"))
            if not is_sec and remaining <= 0:
                continue
            target_state = result.get("target_state", "candidate")
            _set_state(con, fp, target_state, result["reason"], now)
            _log_action(con, fp, "demote", "allow", target_state,
                        result["reason"], now)
            actions.append({"fp": fp, **result})
            just_demoted.add(fp)
            if not is_sec:
                remaining -= 1

    # 仅评估最新评分通过硬性条件(hard_pass=1)的 candidate 源，按总分降序；
    # 排除本轮刚被降级的源，防止同轮「降级 -> 立刻重新晋级」振荡。
    candidates = [
        r[0]
        for r in con.execute(
            "SELECT s.fingerprint "
            "FROM score_snapshot s "
            "LEFT JOIN list_state ls ON ls.fingerprint = s.fingerprint "
            "WHERE s.id IN (SELECT MAX(id) FROM score_snapshot GROUP BY fingerprint) "
            "  AND s.hard_pass = 1 "
            "  AND COALESCE(ls.state, 'candidate') = 'candidate' "
            "ORDER BY s.total_score DESC"
        ).fetchall()
        if r[0] not in just_demoted
    ]

    # 再评估晋级
    for fp in candidates:
        if remaining <= 0:
            break
        result = evaluate_promotion(con, fp)
        if result["action"] == "promote":
            _set_state(con, fp, "allow", result["reason"], now)
            _log_action(con, fp, "promote", "candidate", "allow",
                        result["reason"], now)
            actions.append({"fp": fp, **result})
            remaining -= 1
        elif result["action"] == "swap":
            target_fp = result["target_fp"]
            _set_state(con, target_fp, "candidate", f"被 {fp[:8]} 挤出", now)
            _set_state(con, fp, "allow", result["reason"], now)
            # swap 记为单条日志，避免双倍消耗 daily_changes 配额
            _log_action(con, fp, "swap", "candidate", "allow",
                        f"替换 {target_fp[:8]}: {result['reason']}", now)
            actions.append({"fp": fp, **result})
            remaining -= 1

    con.commit()

    summary = {
        "evaluated": total_fps,
        "promoted": sum(1 for a in actions if a["action"] == "promote"),
        "demoted": sum(1 for a in actions if a["action"] == "demote"),
        "daily_changes_used": MAX_DAILY_CHANGES - remaining,
        "actions": actions,
    }

    if report_path:
        Path(report_path).parent.mkdir(parents=True, exist_ok=True)
        Path(report_path).write_text(
            json.dumps({"summary": summary, "generated_at": now},
                      ensure_ascii=False, indent=2), encoding="utf-8")

    con.close()
    return summary


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--db", default=str(HERE / "data" / "sources.db"))
    p.add_argument("--report",
                   default=str(HERE / "reports" / "promotion-report.json"))
    p.add_argument("--bootstrap", action="store_true",
                   help="冷启动模式：若 allow 池未满 30，本轮允许一次性补齐至正式配额")
    args = p.parse_args()
    result = run_promote_demote(args.db, report_path=args.report, bootstrap=args.bootstrap)
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
