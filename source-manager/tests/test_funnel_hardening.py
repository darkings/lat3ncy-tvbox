#!/usr/bin/env python3
"""Tests for adult backfill cleanup, high-score coverage boost, trailer filtering, and AppGet/XBPQ."""

from __future__ import annotations

import importlib.util
import sqlite3
from datetime import datetime, timezone
from pathlib import Path

from ponyo_source_manager.discovery import maccms_collector
from ponyo_source_manager.probes import coverage_scheduler, http_spider_probe
from ponyo_source_manager.scoring import scorer


def _load_cleanup():
    script_path = Path(__file__).resolve().parents[1] / "scripts" / "cleanup_adult_sources.py"
    spec = importlib.util.spec_from_file_location("cleanup_adult_sources", script_path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _init_db(db_path: Path) -> sqlite3.Connection:
    con = sqlite3.connect(db_path)
    con.execute("CREATE TABLE raw_source(id INTEGER PRIMARY KEY, name TEXT, api TEXT, type INTEGER, ext TEXT)")
    con.execute("CREATE TABLE norm_source(raw_id INTEGER, fingerprint TEXT)")
    con.execute("CREATE TABLE list_state(fingerprint TEXT PRIMARY KEY, state TEXT, reason TEXT, updated_at TEXT)")
    con.execute("CREATE TABLE conn_probe(fingerprint TEXT, timeslot TEXT, probed_at TEXT, ok INTEGER, target_url TEXT)")
    con.execute(
        "CREATE TABLE drpy_test_result(id INTEGER PRIMARY KEY AUTOINCREMENT, fingerprint TEXT, test_type TEXT, keyword TEXT, success INTEGER, latency_ms INTEGER, tested_at TEXT, run_id TEXT, adapter_version TEXT, evidence_json TEXT)"
    )
    con.execute("CREATE TABLE media_probe(fingerprint TEXT, quality_tier TEXT, duration_pass INTEGER, success INTEGER, error TEXT, probed_at TEXT)")
    con.execute(
        "CREATE TABLE score_snapshot(fingerprint TEXT, timeslot TEXT, play_success REAL, stability REAL, speed_score REAL, func_score REAL, quality_score REAL, total_score REAL, p50_ms INTEGER, p95_ms INTEGER, peak_speed_ms INTEGER, consecutive_fail INTEGER, hard_pass INTEGER, scored_at TEXT)"
    )
    return con


def test_cleanup_adult_sources_and_scorer_skips_adult(tmp_path):
    db_path = tmp_path / "adult.db"
    con = _init_db(db_path)
    con.execute("INSERT INTO raw_source VALUES(1, '奶子资源', 'https://a.example.net/api', 1, '')")
    con.execute("INSERT INTO raw_source VALUES(2, '高清电影', 'https://hd.example.net/api', 1, '')")
    con.execute("INSERT INTO norm_source VALUES(1, 'fp_adult')")
    con.execute("INSERT INTO norm_source VALUES(2, 'fp_clean')")
    con.execute("INSERT INTO list_state VALUES('fp_adult', 'allow', 'legacy', '2026-01-01T00:00:00+00:00')")
    con.commit()
    con.close()

    mod = _load_cleanup()
    dry = mod.cleanup_adult_sources(db_path, dry_run=True)
    assert dry["marked_deny"] == 1
    assert dry["previously_allow"] == 1

    # Scorer skips adult even before backfill
    res = scorer.run_scoring(str(db_path))
    assert res["skipped_adult"] == 1
    assert res["total_scored"] == 1

    applied = mod.cleanup_adult_sources(db_path, dry_run=False)
    assert applied["marked_deny"] == 1
    con = sqlite3.connect(db_path)
    state = con.execute("SELECT state FROM list_state WHERE fingerprint='fp_adult'").fetchone()[0]
    con.close()
    assert state == "deny"


def test_coverage_scheduler_prioritizes_high_score_near_miss_candidates(tmp_path):
    db_path = tmp_path / "sched.db"
    con = _init_db(db_path)
    now = datetime.now(timezone.utc).isoformat()
    con.execute(
        "INSERT INTO score_snapshot VALUES('fp_high','daily',1,1,1,1,1,88.0,500,600,NULL,0,0,?)",
        (now,),
    )
    con.execute(
        "INSERT INTO score_snapshot VALUES('fp_low','daily',0,0,0,0,0,10.0,NULL,NULL,NULL,3,0,?)",
        (now,),
    )
    con.commit()
    active = coverage_scheduler.load_priority_active_fps(con)
    con.close()
    assert "fp_high" in active
    assert "fp_low" not in active


def test_maccms_extract_play_urls_prefers_feature_over_trailer():
    detail = {
        "vod_play_from": "HD$$$HD2",
        "vod_play_url": "先导预告$https://cdn.example.net/trailer.m3u8#正片$https://cdn.example.net/main.m3u8",
    }
    urls = maccms_collector.extract_play_urls(detail)
    assert urls == ["https://cdn.example.net/main.m3u8"]


def test_http_spider_probe_handles_appget_dict_encrypted_and_xbpq_cate_url(monkeypatch):
    monkeypatch.setattr(http_spider_probe.net, "check_public_url", lambda u, timeout=10.0: u)

    enc = http_spider_probe.probe_app_ys("N5u2FS3i/elUFAoSVYBzne8+r0r/kX1E+KdfHQ6FVY6/wHmWZoFfjCv2f3YfjfSb")
    assert enc["success"] == 0
    assert enc["stage"] == "encrypted_ext"

    res_dict = http_spider_probe.probe_app_ys(
        "{'host': 'https://dy.example.net/', 'datakey': '1111111111111111'}",
        fetch_text=lambda u, **_kw: '{"list":[{"vod_id":"1","vod_name":"庆余年","vod_play_url":"第1集$https://cdn.example.net/1.m3u8"}]}',
        playback_check=lambda url, mode="fast": {"success": 1},
    )
    assert res_dict["success"] == 1
    assert res_dict["play_url"] == "https://cdn.example.net/1.m3u8"

    res_xbpq = http_spider_probe.probe_xbpq(
        "{'分类url': 'https://www.jkdy.cc/vodshow/{cateId}.html'}",
        fetch_text=lambda u, **_kw: "<html>" + "vod" * 100 + "</html>",
    )
    assert res_xbpq["success"] == 1
    assert res_xbpq["target_url"] == "https://www.jkdy.cc/"
