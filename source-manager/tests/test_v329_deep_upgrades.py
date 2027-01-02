"""Tests for v3.2.9 deep upgrades across source-manager."""
from __future__ import annotations

import hashlib
import importlib.util
import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path

from fastapi import Request

from ponyo_source_manager.api import children
from ponyo_source_manager.core import db as sm_db
from ponyo_source_manager.probes import drpy_runner, live, live_registry
from ponyo_source_manager.scoring import promote_demote, scorer

SCRIPTS_DIR = Path(__file__).resolve().parents[1] / "scripts"


def _load_script(name: str):
    path = SCRIPTS_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_scorer_ignores_transient_ffprobe_timeout_in_duration_gate(tmp_path: Path):
    con = sm_db.connect(tmp_path / "s.db")
    con.execute(
        "CREATE TABLE media_probe ("
        "fingerprint TEXT, quality_tier TEXT, duration_pass INTEGER, "
        "success INTEGER, error TEXT, duration_s REAL, ffprobe_success INTEGER, probed_at TEXT)"
    )
    now_iso = datetime.now(timezone.utc).isoformat()
    # 1 confirmed ok duration + 1 transient ffprobe timeout -> still 100% measured pass
    con.execute(
        "INSERT INTO media_probe VALUES ('fp1', 'fhd', 1, 1, NULL, 5400, 1, ?)",
        (now_iso,),
    )
    con.execute(
        "INSERT INTO media_probe VALUES ('fp1', NULL, 0, 0, 'ffprobe timeout', NULL, 0, ?)",
        (now_iso,),
    )
    con.commit()
    q = scorer.compute_quality(con, "fp1", days=7)
    assert q["duration_total"] == 1
    assert q["duration_pass_rate"] == 1.0

    # Confirmed short stream still fails
    con.execute(
        "INSERT INTO media_probe VALUES ('fp1', 'fhd', 0, 1, 'short vod', 30, 1, ?)",
        (now_iso,),
    )
    con.commit()
    q2 = scorer.compute_quality(con, "fp1", days=7)
    assert q2["duration_total"] == 2
    assert q2["duration_pass_rate"] == 0.5
    con.close()


def test_drpy_runner_rule_url_and_drpy2_failure_signatures():
    src = {
        "origin": "https://example.com/sub.json",
        "api": "csp_Drpy",
        "ext": "./js/foo.js",
    }
    url = drpy_runner._resolve_drpy2_rule_url(src)
    assert url == "https://example.com/js/foo.js"

    sig, _ = drpy_runner.classify_failure_signature(
        {"error": "drpy2 runtime http 500 internal error"}, "search"
    )
    assert sig == "t4_http_500"
    sig2, _ = drpy_runner.classify_failure_signature(
        {"error": "drpy2 search returned an empty list"}, "search"
    )
    assert sig2 == "search_empty"


def test_live_registry_resets_zero_yield_and_traditional_aliases(tmp_path: Path):
    reg = live_registry.LiveRegistry(tmp_path / "live.db")
    reg.upsert_source(
        canonical_url="https://src.example/1.m3u",
        url="https://src.example/1.m3u",
        key="s1",
        name="s1",
    )
    for _ in range(5):
        reg.record_yield_result("https://src.example/1.m3u", verified_count=0, max_zero_yield=5)
    reg.record_fetch_result("https://src.example/1.m3u", ok=True, target_routes_found=10)
    con = sqlite3.connect(str(tmp_path / "live.db"))
    row = con.execute(
        "SELECT status, consec_zero_yield FROM live_upstream_sources WHERE key='s1'"
    ).fetchone()
    con.close()
    assert row == ("active", 0)

    assert live._normalize_channel_name("鳳凰香港") == "凤凰香港"
    assert live._normalize_channel_name("廣東體育") == "广东体育"
    assert live._normalize_channel_name("SMG纪实人文") == "上海纪实人文"


def test_children_poster_title_clean_and_proxy_ip_trust():
    assert children._clean_poster_title("[4K] 沙丘2 (2024) HD中字") == "沙丘2"
    assert children._clean_poster_title("庆余年【国语版】 1080P") == "庆余年"
    assert children._clean_poster_title("未命名内容") == ""
    assert children._clean_poster_title("A") == ""

    def _make_req(peer: str, real_ip: str) -> Request:
        scope = {
            "type": "http",
            "method": "GET",
            "path": "/jx/parse",
            "headers": [(b"x-real-ip", real_ip.encode("ascii"))],
            "client": (peer, 12345),
        }
        return Request(scope)

    # Direct external client cannot spoof X-Real-IP
    assert children._extract_client_ip(_make_req("203.0.113.5", "1.2.3.4")) == "203.0.113.5"
    # Trusted local reverse proxy X-Real-IP is honored
    assert children._extract_client_ip(_make_req("172.19.0.1", "198.51.100.7")) == "198.51.100.7"


def test_jx_parse_server_uses_lock_safe_acquire_and_28s_cap():
    jx = _load_script("jx_parse_server")
    assert hasattr(jx, "_acquire_browser")
    assert hasattr(jx, "_release_active_page")
    src = (SCRIPTS_DIR / "jx_parse_server.py").read_text(encoding="utf-8")
    assert "min(float(timeout), 28.0)" in src


def test_cleanup_expired_jar_files_keeps_active_and_spider(tmp_path: Path):
    con = sm_db.connect(tmp_path / "db.db")
    con.execute(
        "CREATE TABLE dependency_asset_approval "
        "(content_sha256 TEXT PRIMARY KEY, asset_type TEXT, status TEXT, expires_at TEXT)"
    )
    active_sha = hashlib.sha256(b"active").hexdigest()
    expired_sha = hashlib.sha256(b"expired").hexdigest()
    future = (datetime.now(timezone.utc) + timedelta(days=30)).isoformat()
    past = (datetime.now(timezone.utc) - timedelta(days=10)).isoformat()
    con.execute("INSERT INTO dependency_asset_approval VALUES (?, 'jar', 'approved', ?)", (active_sha, future))
    con.execute("INSERT INTO dependency_asset_approval VALUES (?, 'jar', 'approved', ?)", (expired_sha, past))
    con.commit()

    jar_dir = tmp_path / "jars"
    jar_dir.mkdir()
    (jar_dir / f"{active_sha}.jar").write_bytes(b"active")
    (jar_dir / f"{expired_sha}.jar").write_bytes(b"expired")
    (jar_dir / "spider.jar").write_bytes(b"spider")

    res = sm_db.cleanup_expired_jar_files(con, jar_dir)
    assert res["removed"] == 1
    assert (jar_dir / f"{active_sha}.jar").is_file()
    assert (jar_dir / "spider.jar").is_file()
    assert not (jar_dir / f"{expired_sha}.jar").is_file()
    con.close()


def test_promote_demote_consecutive_fail_aligned():
    assert promote_demote.DEMOTE_CONSECUTIVE_FAIL_TIMESLOTS == 3
    assert promote_demote.MIN_OBSERVATION_DAYS == 7
