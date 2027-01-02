#!/usr/bin/env python3
"""Tests for P1 drpy2 reviewed routing, backoff, HLS ad detection, and HD line selection."""

from __future__ import annotations

import json
import sqlite3
from datetime import datetime, timezone

from ponyo_source_manager.discovery.maccms_collector import extract_play_urls
from ponyo_source_manager.probes import drpy_runner
from ponyo_source_manager.probes.playback import parse_m3u8
from ponyo_source_manager.publishing.generate_subscription import _sanitize_published_site
from ponyo_source_manager.scheduler import generate_crontab


def test_parse_m3u8_detects_discontinuity_and_ad_suspected():
    m3u8 = "\n".join([
        "#EXTM3U",
        "#EXTINF:10.0,",
        "https://main.cdn/seg1.ts",
        "#EXT-X-DISCONTINUITY",
        "#EXTINF:15.0,",
        "https://ad.cdn/ad1.ts",
        "#EXT-X-DISCONTINUITY",
        "#EXTINF:10.0,",
        "https://main.cdn/seg2.ts",
        "#EXT-X-ENDLIST",
    ])
    parsed = parse_m3u8(m3u8)
    assert parsed["discontinuity_count"] == 2
    assert parsed["ad_suspected"] is True
    assert parsed["distinct_segment_hosts"] == 2

    clean = "\n".join([
        "#EXTM3U",
        "#EXTINF:10.0,",
        "https://main.cdn/seg1.ts",
        "#EXTINF:10.0,",
        "https://main.cdn/seg2.ts",
        "#EXT-X-ENDLIST",
    ])
    clean_parsed = parse_m3u8(clean)
    assert clean_parsed["discontinuity_count"] == 0
    assert clean_parsed["ad_suspected"] is False


def test_extract_play_urls_prefers_hd_m3u8_over_share():
    detail = {
        "vod_play_from": "yun$$$4K蓝光m3u8",
        "vod_play_url": "第1集$https://example.net/share/123$$$第1集$https://cdn.net/ep1.m3u8",
    }
    urls = extract_play_urls(detail)
    assert urls[0] == "https://cdn.net/ep1.m3u8"
    assert urls[1] == "https://example.net/share/123"


def test_drpy2_reviewed_route_matches_proxy_stripped_rule():
    canonical = "https://raw.githubusercontent.com/org/repo/main/js/4k.js"
    proxied = f"https://ghfast.top/{canonical}"
    src = {
        "id": 1,
        "origin": "https://config.test/box.json",
        "site_key": "4K影院",
        "name": "4K影院",
        "type": 3,
        "api": "./libs/drpy2.min.js",
        "ext": proxied,
        "raw_json": json.dumps({"api": "./libs/drpy2.min.js", "ext": proxied}),
    }
    unreviewed = drpy_runner.classify_drpy_route(src, reviewed_drpy2_rules={})
    assert unreviewed["route"] == "drpy2_shadow_needs_endpoint"

    reviewed = drpy_runner.classify_drpy_route(
        src, reviewed_drpy2_rules={canonical: {"module": "r0001-abc"}}
    )
    assert reviewed["route"] == drpy_runner.DRPY2_REVIEWED_ROUTE
    assert reviewed["reviewed_rule_url"] == canonical


def test_backoff_fingerprints_skips_repeated_failures(tmp_path):
    db = tmp_path / "b.db"
    con = sqlite3.connect(db)
    con.execute(
        "CREATE TABLE drpy_test_result "
        "(fingerprint TEXT, run_id TEXT, success INT, tested_at TEXT)"
    )
    now = datetime.now(timezone.utc).isoformat()
    for i in range(5):
        con.execute(
            "INSERT INTO drpy_test_result VALUES ('fp-dead', ?, 0, ?)",
            (f"r{i}", now),
        )
    for i in range(4):
        con.execute(
            "INSERT INTO drpy_test_result VALUES ('fp-retry', ?, 0, ?)",
            (f"r{i}", now),
        )
    con.execute(
        "INSERT INTO drpy_test_result VALUES ('fp-live', 'r9', 1, ?)", (now,)
    )
    con.commit()
    con.close()

    skipped = drpy_runner._backoff_fingerprints(db, min_fails=5, hours=72)
    assert skipped == {"fp-dead"}


def test_sanitize_published_site_blocks_loopback_canary():
    assert _sanitize_published_site({"api": "http://127.0.0.1:5758/api/foo"}) is None
    rewritten = _sanitize_published_site(
        {"key": "k", "type": 4, "api": "http://127.0.0.1:5757/api/demo?pwd=abc"}
    )
    assert rewritten is not None
    assert rewritten["api"] == "https://api.ponyo.fun/drpys/rule?name=demo"
    assert rewritten["type"] == 3


def test_generate_crontab_includes_hybrid_drpy2_env(monkeypatch):
    monkeypatch.delenv("DRPY2_ADAPTER", raising=False)
    monkeypatch.delenv("DRPY2_RULE_MAP_FILE", raising=False)
    cron = generate_crontab("/opt/ponyo-source-manager/data/sources.db", python="/usr/bin/python3")
    assert "hybrid-http-adapter.js" in cron
    assert "DRPY2_DR2_BASE_URL=" in cron
    assert "DRPY2_RULE_MAP_FILE=" in cron
