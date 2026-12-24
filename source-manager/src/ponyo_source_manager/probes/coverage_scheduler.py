#!/usr/bin/env python3
"""源级公平时段覆盖调度器（方案A）。

背景
----
原 probe_conn 的增量窗口以「URL 在 24h 内是否成功」为跳过依据，
而四个时段（morning/noon/evening/night）的 cron 间隔仅 3-9h，
全部小于 24h 窗口。这导致：

  * evening 距同名前次运行恰好 24h，每轮全量重探（约 4000 URL）；
  * morning/noon/night 距前一时段仅 3-9h，绝大多数 URL 被跳过，
    只探测 hash%4 分片的 1/4（约 900 URL）；
  * 结果：evening 吞占约 80% 探测预算，其他时段覆盖严重不足；
  * 实测 7 天内 4371 个源只覆盖 1 个时段，无法满足
    scorer 的 MIN_SLOTS_REQUIRED=3，hard_pass 恒为 0。

本模块改为「以源（fingerprint）为调度单位」，按覆盖缺口分配预算：

  P0 当前时段未覆盖 且 总覆盖 < 3   -> 补缺口（最高优先）
  P1 当前时段未覆盖 且 总覆盖 >= 3  -> 冲 full_coverage
  P2 当前时段已覆盖 且 总覆盖 < 3   -> 低频复测
  P3 当前时段已覆盖 且 总覆盖 >= 3  -> 最低频

评分口径保持一致：与 scorer.compute_timeslot_completeness 相同，
同一 (fingerprint, timeslot, probed_at) 批次 MIN(ok)=1 才算该时段达标。
"""

from __future__ import annotations

import sqlite3
from collections import defaultdict

from ponyo_source_manager.core.db import utc_cutoff_iso

# 四个时段，顺序与 cron 执行顺序一致
SLOTS = ("morning", "noon", "evening", "night")

# 与 scorer.MIN_SLOTS_REQUIRED 保持一致，不得降低
MIN_SLOTS_REQUIRED = 3

# 覆盖统计窗口（天），与 scorer 默认 days=7 一致
COVERAGE_WINDOW_DAYS = 7

# 优先级桶编号（数字越小越优先）
PRIO_FILL_GAP = 0      # 当前时段未覆盖 且 总覆盖 < 3
PRIO_FULL_COVERAGE = 1  # 当前时段未覆盖 且 总覆盖 >= 3
PRIO_RETEST_LOW = 2     # 当前时段已覆盖 且 总覆盖 < 3
PRIO_RETEST_HIGH = 3    # 当前时段已覆盖 且 总覆盖 >= 3


def load_coverage(
    con: sqlite3.Connection,
    *,
    days: int = COVERAGE_WINDOW_DAYS,
) -> dict[str, set[str]]:
    """读取每个源近 N 天已成功覆盖的时段集合。

    口径与 scorer.compute_timeslot_completeness 完全一致：
    按 (fingerprint, timeslot, probed_at) 分组，批次内 MIN(ok)=1 才算达标。
    这样调度目标与评分目标严格对齐，避免「调度认为覆盖了、评分不认」。
    """
    cutoff = utc_cutoff_iso(days=days)
    rows = con.execute(
        "SELECT fingerprint, timeslot, probed_at, MIN(ok) AS batch_ok "
        "FROM conn_probe WHERE probed_at >= ? "
        "GROUP BY fingerprint, timeslot, probed_at",
        (cutoff,),
    ).fetchall()

    covered: dict[str, set[str]] = defaultdict(set)
    for fp, slot, _probed_at, batch_ok in rows:
        if batch_ok == 1 and slot:
            covered[fp].add(slot)
    return covered


def load_last_probed(con: sqlite3.Connection) -> dict[str, str]:
    """读取每个源最近一次探测时间，用于在同优先级桶内做公平轮转，避免死源永久饿死活源。"""
    rows = con.execute(
        "SELECT fingerprint, MAX(probed_at) FROM conn_probe GROUP BY fingerprint"
    ).fetchall()
    return {fp: str(ts or "") for fp, ts in rows}


def classify_priority(
    covered_slots: set[str],
    timeslot: str,
) -> int:
    """判定单个源在本轮的优先级桶。"""
    n_covered = len(covered_slots)
    has_current = timeslot in covered_slots

    if not has_current and n_covered < MIN_SLOTS_REQUIRED:
        return PRIO_FILL_GAP
    if not has_current and n_covered >= MIN_SLOTS_REQUIRED:
        return PRIO_FULL_COVERAGE
    if has_current and n_covered < MIN_SLOTS_REQUIRED:
        return PRIO_RETEST_LOW
    return PRIO_RETEST_HIGH


def _load_denied_fps(con: sqlite3.Connection) -> set[str]:
    """返回 list_state 中已标记为 deny 的指纹集合（缺表时安全返回空集）。"""
    try:
        return {
            str(fp)
            for (fp,) in con.execute(
                "SELECT fingerprint FROM list_state WHERE state='deny'"
            ).fetchall()
            if fp
        }
    except sqlite3.OperationalError:
        return set()


def load_priority_tiers(
    con: sqlite3.Connection,
    *,
    days: int = COVERAGE_WINDOW_DAYS,
) -> dict[str, int]:
    """按优先级分层返回待预留复测的非 deny 活跃指纹。

    Tier 0: allow 已准入源
    Tier 1: 近 N 天评分 >= 50 的非 deny 候选源（补齐多时段覆盖最有机会晋级）
    Tier 2: 近 N 天 drpy/maccms 功能测试通过的源
    Tier 3: 近 N 天连通探测成功过的源
    """
    cutoff = utc_cutoff_iso(days=days)
    denied = _load_denied_fps(con)
    tiers: dict[str, int] = {}
    queries = (
        (0, "SELECT fingerprint FROM list_state WHERE state='allow'", ()),
        (
            1,
            "SELECT DISTINCT s.fingerprint FROM score_snapshot s "
            "LEFT JOIN list_state ls ON ls.fingerprint = s.fingerprint "
            "WHERE s.total_score >= 50 AND s.scored_at >= ? "
            "AND COALESCE(ls.state, 'candidate') <> 'deny'",
            (cutoff,),
        ),
        (
            2,
            "SELECT DISTINCT fingerprint FROM drpy_test_result WHERE success=1 AND tested_at >= ?",
            (cutoff,),
        ),
        (
            3,
            "SELECT DISTINCT fingerprint FROM conn_probe WHERE ok=1 AND probed_at >= ?",
            (cutoff,),
        ),
    )
    for tier, sql, params in queries:
        try:
            for (fp,) in con.execute(sql, params).fetchall():
                if not fp:
                    continue
                fp_s = str(fp)
                if fp_s in denied:
                    continue
                tiers.setdefault(fp_s, tier)
        except sqlite3.OperationalError:
            continue
    return tiers


def load_priority_active_fps(
    con: sqlite3.Connection,
    *,
    days: int = COVERAGE_WINDOW_DAYS,
) -> set[str]:
    """Return allow-listed and recently active non-deny fingerprints for reserved re-probing."""
    return set(load_priority_tiers(con, days=days).keys())


def plan_round(
    covered: dict[str, set[str]],
    all_fingerprints: list[str],
    timeslot: str,
    *,
    budget: int,
    last_probed: dict[str, str] | None = None,
    priority_fps: set[str] | None = None,
    priority_tiers: dict[str, int] | None = None,
    reserved_ratio: float = 0.50,
) -> dict:
    """为本轮挑选要探测的源。

    桶内优先选择已覆盖时段更多（如已覆盖 2 个时段、只差 1 个即可达标 MIN_SLOTS_REQUIRED=3）的源，
    再按 (last_probed_at IS NOT NULL, last_probed_at ASC, fingerprint ASC) 公平轮转，
    防止 P0 中超过预算的 0 时段死源永久饿死即将晋级的活跃源。
    传入 priority_fps 或 priority_tiers 时，固定预留 reserved_ratio 比例预算给
    allow 与活跃源，并按 tier（allow > 高分候选 > 功能通过 > 连通活跃）排序。
    """
    if priority_tiers is not None and priority_fps is None:
        priority_fps = set(priority_tiers.keys())

    buckets: dict[int, list[str]] = defaultdict(list)
    for fp in all_fingerprints:
        prio = classify_priority(covered.get(fp, set()), timeslot)
        buckets[prio].append(fp)

    def sort_key(fp: str) -> tuple:
        if last_probed is not None:
            return (1 if last_probed.get(fp) else 0, last_probed.get(fp) or "", fp)
        return (0, "", fp)

    def fill_key(fp: str) -> tuple:
        return (-len(covered.get(fp, set())), sort_key(fp))

    for prio in buckets:
        buckets[prio].sort(key=fill_key if prio == PRIO_FILL_GAP else sort_key)

    selected: list[str] = []
    selected_set: set[str] = set()
    reserved_selected: list[str] = []

    if priority_fps and budget > 0 and reserved_ratio > 0:
        reserved_budget = min(budget, max(1, int(budget * reserved_ratio)))
        active_pool = [fp for fp in all_fingerprints if fp in priority_fps]
        active_pool.sort(
            key=lambda fp: (
                priority_tiers.get(fp, 99) if priority_tiers else 0,
                classify_priority(covered.get(fp, set()), timeslot),
                -len(covered.get(fp, set())),
                sort_key(fp),
            )
        )
        for fp in active_pool:
            if len(reserved_selected) >= reserved_budget:
                break
            reserved_selected.append(fp)
            selected.append(fp)
            selected_set.add(fp)

    for prio in sorted(buckets):
        for fp in buckets[prio]:
            if len(selected) >= budget:
                break
            if fp in selected_set:
                continue
            selected.append(fp)
            selected_set.add(fp)
        if len(selected) >= budget:
            break

    return {
        "timeslot": timeslot,
        "budget": budget,
        "selected": selected,
        "reserved_active_selected": len(reserved_selected),
        "bucket_sizes": {k: len(v) for k, v in sorted(buckets.items())},
        "selected_by_bucket": {
            k: sum(1 for fp in selected if classify_priority(
                covered.get(fp, set()), timeslot) == k)
            for k in sorted(buckets)
        },
    }


def coverage_distribution(
    covered: dict[str, set[str]],
    all_fingerprints: list[str],
) -> dict[int, int]:
    """统计覆盖时段数分布，用于报告与回归验证。"""
    dist: dict[int, int] = defaultdict(int)
    for fp in all_fingerprints:
        dist[len(covered.get(fp, set()))] += 1
    return dict(sorted(dist.items()))
