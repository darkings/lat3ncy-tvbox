#!/usr/bin/env python3
"""Tests for P3 dynamic HD direct_parse pool and daily health summary."""

from __future__ import annotations

import importlib.util
import sqlite3
from pathlib import Path

from ponyo_source_manager.api import direct_parse as dp

_SUMMARY_PATH = Path(__file__).resolve().parents[1] / "scripts" / "daily_health_summary.py"
_SPEC = importlib.util.spec_from_file_location("daily_health_summary", _SUMMARY_PATH)
assert _SPEC and _SPEC.loader
_SUMMARY_MOD = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(_SUMMARY_MOD)
build_health_summary = _SUMMARY_MOD.build_health_summary


def test_load_dynamic_direct_sources_merges_hd_and_skips_adult(tmp_path):
    db = tmp_path / "dyn.db"
    con = sqlite3.connect(db)
    con.execute("CREATE TABLE raw_source (id INT, name TEXT, api TEXT)")
    con.execute("CREATE TABLE norm_source (raw_id INT, fingerprint TEXT)")
    con.execute("CREATE TABLE list_state (fingerprint TEXT, state TEXT)")
    con.execute("CREATE TABLE media_probe (fingerprint TEXT, success INT, quality_tier TEXT)")
    con.execute("CREATE TABLE score_snapshot (fingerprint TEXT, total_score REAL, scored_at TEXT)")
    con.executemany(
        "INSERT INTO raw_source VALUES(?,?,?)",
        [
            (1, "新4K采集", "https://uhd.example.net/api.php/provide/vod/"),
            (2, "成人FHD", "https://apidanaizi.com/api.php/provide/vod/"),
            (3, "非凡镜像", "https://ffzy.tv/api.php/provide/vod/?ac=list"),
        ],
    )
    con.executemany(
        "INSERT INTO norm_source VALUES(?,?)",
        [(1, "fp-uhd"), (2, "fp-adult"), (3, "fp-dup")],
    )
    con.executemany(
        "INSERT INTO media_probe VALUES(?,?,?)",
        [("fp-uhd", 1, "uhd"), ("fp-adult", 1, "fhd"), ("fp-dup", 1, "fhd")],
    )
    con.execute("INSERT INTO score_snapshot VALUES('fp-uhd', 90.0, '2026-12-01')")
    con.commit()
    con.close()

    pool = dp.load_dynamic_direct_sources(db_path=db, max_extra=4)
    apis = [s["api"] for s in pool]
    assert "https://uhd.example.net/api.php/provide/vod/" in apis
    assert all("apidanaizi" not in a for a in apis)
    assert len(pool) == len(dp.DIRECT_SOURCES) + 1


def test_build_health_summary_reports_funnel_and_adapters(tmp_path):
    db = tmp_path / "summary.db"
    con = sqlite3.connect(db)
    con.execute("CREATE TABLE raw_source (id INT)")
    con.execute("CREATE TABLE list_state (fingerprint TEXT, state TEXT)")
    con.execute("CREATE TABLE media_probe (fingerprint TEXT, success INT, quality_tier TEXT)")
    con.execute("CREATE TABLE score_snapshot (fingerprint TEXT, hard_pass INT, scored_at TEXT)")
    con.execute(
        "CREATE TABLE drpy_test_result "
        "(fingerprint TEXT, test_type TEXT, success INT, adapter_version TEXT, evidence_json TEXT)"
    )
    con.executemany("INSERT INTO raw_source VALUES(?)", [(1,), (2,)])
    con.executemany("INSERT INTO list_state VALUES(?,?)", [("a", "allow"), ("b", "candidate")])
    con.executemany("INSERT INTO media_probe VALUES(?,?,?)", [("a", 1, "fhd"), ("b", 1, "uhd")])
    con.executemany(
        "INSERT INTO score_snapshot VALUES(?,?,?)",
        [("a", 1, "2026-12-01"), ("b", 0, "2026-12-01")],
    )
    con.executemany(
        "INSERT INTO drpy_test_result VALUES(?,?,?,?,?)",
        [
            ("a", "playback", 1, "maccms-media-v1", '{"ad_suspected": false}'),
            ("b", "playback", 0, "maccms-media-v1", '{"ad_suspected": true}'),
        ],
    )
    con.commit()
    con.close()

    summary = build_health_summary(db)
    assert summary["total_raw_sources"] == 2
    assert summary["funnel"] == {"latest_scored": 2, "hard_pass": 1, "allow": 1}
    assert summary["media_quality"]["distinct_fhd_plus"] == 2
    assert summary["media_quality"]["distinct_uhd"] == 1
    assert summary["ad_suspected_playback_rows"] == 1
    assert summary["adapters"]["maccms-media-v1"]["pass_rate"] == 0.5
