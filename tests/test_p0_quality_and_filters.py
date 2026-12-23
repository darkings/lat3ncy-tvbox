#!/usr/bin/env python3
"""Tests for P0 codec-aware HD classification, adult pre-filters, and allow dedup."""

from __future__ import annotations

import sqlite3

from ponyo_source_manager.core.source_filters import (
    canonical_api_key,
    is_adult_source,
    strip_github_proxy,
)
from ponyo_source_manager.probes.media_quality import analyze_stream, classify_quality
from ponyo_source_manager.publishing.generate_subscription import _apply_site_dedup
from ponyo_source_manager.scoring import promote_demote


def test_strip_github_proxy_unwraps_common_mirrors():
    expected = "https://raw.githubusercontent.com/gaotianliuyun/gao/master/js/139.js"
    assert (
        strip_github_proxy(
            "https://ghproxy.net/https://raw.githubusercontent.com/gaotianliuyun/gao/master/js/139.js"
        )
        == expected
    )
    assert (
        strip_github_proxy(
            "https://gh-proxy.org/https://raw.githubusercontent.com/gaotianliuyun/gao/master/js/139.js"
        )
        == expected
    )
    assert (
        strip_github_proxy(
            "https://ghfast.top/https://raw.githubusercontent.com/gaotianliuyun/gao/master/js/139.js"
        )
        == expected
    )
    assert (
        strip_github_proxy(
            "https://raw.kkgithub.com/gaotianliuyun/gao/master/js/139.js"
        )
        == expected
    )
    assert strip_github_proxy(expected) == expected


def test_canonical_api_key_normalizes_mirrors_and_noise():
    a = canonical_api_key("http://lovedan.net/api.php/provide/vod")
    b = canonical_api_key("https://www.lovedan.net/api.php/provide/vod/?ac=list")
    c = canonical_api_key("https://lovedan.net/api.php/provide/vod/from/lzm3u8/at/json")
    assert a == b == c == "lovedan.net/api.php/provide/vod"


def test_is_adult_source_catches_hosts_and_exempts_webdav():
    assert is_adult_source("森林资源", "https://slapibf.com/api.php/provide/vod/") is True
    assert is_adult_source("高清站", "https://apidanaizi.com/api.php/provide/vod/") is True
    assert is_adult_source("极品福利", "https://example.net/api.php/provide/vod/") is True
    assert is_adult_source("WebDAV网盘[盘]", "https://pan.example.net/dav") is False
    assert is_adult_source("暴风资源", "https://bfzyapi.com/api.php/provide/vod/") is False


def test_codec_aware_quality_classification_and_portrait_flag():
    assert classify_quality(1080, 1_100_000, width=1920, video_codec="hevc") == "fhd"
    assert classify_quality(2160, 5_500_000, width=3840, video_codec="hevc") == "uhd"
    assert classify_quality(1080, 1_100_000, width=1920, video_codec="h264") == "sd"
    assert classify_quality(1080, 2_000_000, width=1920, video_codec="h264") == "hd"
    assert classify_quality(720, 600_000, width=1280, video_codec="av1") == "hd"

    portrait = analyze_stream(
        {
            "success": True,
            "streams": [
                {
                    "codec_type": "video",
                    "width": 720,
                    "height": 1280,
                    "codec_name": "hevc",
                    "bit_rate": "900000",
                }
            ],
            "format": {"duration": "90"},
        }
    )
    assert portrait["is_portrait"] is True
    assert portrait["quality_tier"] == "hd"


def test_site_dedup_uses_canonical_api_key():
    sites = [
        {"key": "a", "name": "A", "api": "https://www.customhd.tv/api.php/provide/vod/?ac=list"},
        {"key": "b", "name": "B", "api": "http://customhd.tv/api.php/provide/vod/from/m3u8/"},
        {"key": "c", "name": "C", "api": "https://other.tv/api.php/provide/vod/"},
    ]
    deduped = _apply_site_dedup(sites)
    assert [s["key"] for s in deduped] == ["a", "c"]


def test_evaluate_promotion_blocks_adult_and_duplicate_allow_api():
    con = sqlite3.connect(":memory:")
    con.execute("CREATE TABLE raw_source (id INT, name TEXT, api TEXT)")
    con.execute("CREATE TABLE norm_source (raw_id INT, fingerprint TEXT)")
    con.execute("CREATE TABLE list_state (fingerprint TEXT, state TEXT, reason TEXT, updated_at TEXT)")
    con.executemany(
        "INSERT INTO raw_source VALUES(?,?,?)",
        [
            (1, "艾旦", "https://www.lovedan.net/api.php/provide/vod/"),
            (2, "爱胆镜像", "http://lovedan.net/api.php/provide/vod?ac=list"),
            (3, "森林", "https://slapibf.com/api.php/provide/vod/"),
        ],
    )
    con.executemany(
        "INSERT INTO norm_source VALUES(?,?)",
        [(1, "fp-allow"), (2, "fp-dup"), (3, "fp-adult")],
    )
    con.execute("INSERT INTO list_state VALUES('fp-allow','allow','ok','2026-01-01')")

    dup = promote_demote.evaluate_promotion(con, "fp-dup")
    assert dup["action"] == "hold"
    assert "同站点" in dup["reason"]

    adult = promote_demote.evaluate_promotion(con, "fp-adult")
    assert adult["action"] == "hold"
    assert "成人" in adult["reason"]
    con.close()
