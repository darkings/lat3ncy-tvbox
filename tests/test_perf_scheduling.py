#!/usr/bin/env python3
"""Tests for active-source reserved conn_probe quota and scoped scan_security."""

from __future__ import annotations

import json
import sqlite3
from datetime import datetime, timezone

from ponyo_source_manager.core.db import utc_now_iso
from ponyo_source_manager.core.initdb import init_db
from ponyo_source_manager.probes import coverage_scheduler, probe_conn, scan_security


def test_plan_round_reserves_budget_for_active_sources():
    dead_fps = [f"dead-{i:04d}" for i in range(100)]
    active_fps = ["act-1", "act-2", "act-3", "act-4"]
    covered = {fp: {"morning", "noon", "evening"} for fp in active_fps}
    all_fps = dead_fps + active_fps

    plan = coverage_scheduler.plan_round(
        covered,
        all_fps,
        "night",
        budget=10,
        priority_fps=set(active_fps),
        reserved_ratio=0.30,
    )
    assert len(plan["selected"]) == 10
    assert plan["reserved_active_selected"] == 3
    assert len(set(plan["selected"]) & set(active_fps)) == 3


def test_scan_security_scope_active_filters_inactive_sources(tmp_path):
    db = tmp_path / "sec.db"
    init_db(db)
    now = datetime.now(timezone.utc).isoformat()
    con = sqlite3.connect(db)
    con.executemany(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(?,?,?,?,?,?,?,?,?)",
        [
            (1, "b", "o", "k1", "Active", 1, "https://a.example/vod", "", json.dumps({"api": "https://a.example/vod"})),
            (2, "b", "o", "k2", "Stale", 1, "https://b.example/vod", "", json.dumps({"api": "https://b.example/vod"})),
        ],
    )
    con.executemany(
        "INSERT INTO norm_source(raw_id,fingerprint,required_urls,jar_md5) VALUES(?,?,?,?)",
        [
            (1, "fp-active", "[]", ""),
            (2, "fp-stale", "[]", ""),
        ],
    )
    con.executemany(
        "INSERT INTO list_state(fingerprint,state,reason,updated_at) VALUES(?,?,?,?)",
        [
            ("fp-active", "allow", "ok", now),
            ("fp-stale", "candidate", "old", "2020-01-01T00:00:00+00:00"),
        ],
    )
    con.commit()
    con.close()

    rules = tmp_path / "rules.json"
    rules.write_text("[]", encoding="utf-8")
    allowlist = tmp_path / "allow.json"
    allowlist.write_text("[]", encoding="utf-8")

    active_res = scan_security.run_scan(
        db, rules, allowlist, tmp_path / "sec-active.json",
        fetch_text=lambda *_a, **_kw: "", fetch_bytes=lambda *_a, **_kw: b"",
        scope="active",
    )
    assert active_res["scope"] == "active"
    assert active_res["candidate_fingerprints"] == 1

    all_res = scan_security.run_scan(
        db, rules, allowlist, tmp_path / "sec-all.json",
        fetch_text=lambda *_a, **_kw: "", fetch_bytes=lambda *_a, **_kw: b"",
        scope="all",
    )
    assert all_res["scope"] == "all"
    assert all_res["candidate_fingerprints"] == 2


def test_priority_tiers_exclude_deny_and_prioritize_allow_and_high_score(tmp_path):
    db = tmp_path / "tiers.db"
    init_db(db)
    now = utc_now_iso()
    con = sqlite3.connect(db)
    con.executemany(
        "INSERT INTO list_state(fingerprint,state,reason,updated_at) VALUES(?,?,?,?)",
        [
            ("fp-allow", "allow", "ok", now),
            ("fp-high", "candidate", "cand", now),
            ("fp-low", "candidate", "cand", now),
            ("fp-deny", "deny", "blocked", now),
        ],
    )
    con.execute(
        "INSERT INTO score_snapshot(fingerprint,timeslot,total_score,scored_at) VALUES(?,?,?,?)",
        ("fp-high", "morning", 75.0, now),
    )
    con.executemany(
        "INSERT INTO conn_probe(fingerprint,target_url,timeslot,ok,probed_at) VALUES(?,?,?,?,?)",
        [
            ("fp-low", "https://low.example/vod", "morning", 1, now),
            ("fp-deny", "https://deny.example/vod", "morning", 1, now),
        ],
    )
    con.execute(
        "INSERT INTO drpy_test_result(fingerprint,test_type,success,tested_at) VALUES(?,?,?,?)",
        ("fp-deny", "playback", 1, now),
    )
    con.commit()

    tiers = coverage_scheduler.load_priority_tiers(con)
    assert "fp-deny" not in tiers
    assert tiers["fp-allow"] == 0
    assert tiers["fp-high"] == 1
    assert tiers["fp-low"] == 3
    assert "fp-deny" not in coverage_scheduler.load_priority_active_fps(con)

    plan = coverage_scheduler.plan_round(
        {},
        ["fp-low", "fp-high", "fp-allow"],
        "noon",
        budget=2,
        priority_tiers=tiers,
        reserved_ratio=1.0,
    )
    assert plan["selected"] == ["fp-allow", "fp-high"]
    con.close()


def test_probe_conn_skips_denied_sources_by_default(tmp_path):
    db = tmp_path / "skip_deny.db"
    init_db(db)
    now = utc_now_iso()
    con = sqlite3.connect(db)
    con.executemany(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(?,?,?,?,?,?,?,?,?)",
        [
            (1, "b", "o", "k1", "AllowedCand", 1, "https://cand.example/vod", "", "{}"),
            (2, "b", "o", "k2", "DeniedSrc", 1, "https://deny.example/vod", "", "{}"),
        ],
    )
    con.executemany(
        "INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(?,?,?)",
        [
            (1, "fp-cand", json.dumps(["https://cand.example/vod"])),
            (2, "fp-deny", json.dumps(["https://deny.example/vod"])),
        ],
    )
    con.executemany(
        "INSERT INTO list_state(fingerprint,state,reason,updated_at) VALUES(?,?,?,?)",
        [
            ("fp-cand", "candidate", "cand", now),
            ("fp-deny", "deny", "security:high", now),
        ],
    )
    con.commit()
    con.close()

    probed: list[str] = []

    def fake_probe(url, now=None):
        probed.append(url)
        return {
            "dns_ok": 1,
            "tcp_ok": 1,
            "tls_ok": 1,
            "http_status": 200,
            "latency_ms": 40,
            "ok": 1,
            "err": None,
            "probed_at": now,
        }

    res = probe_conn.run_probe(
        db,
        timeslot="noon",
        probe_fn=fake_probe,
        inter_host_delay=0,
    )
    assert probed == ["https://cand.example/vod"]
    assert res["fingerprints"] == 1
