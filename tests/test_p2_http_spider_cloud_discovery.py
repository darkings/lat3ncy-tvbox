#!/usr/bin/env python3
"""Tests for P2 pure-HTTP spider probe, 4K cloud-drive probe, and discovery profiles."""

from __future__ import annotations

import json
from pathlib import Path

from ponyo_source_manager.discovery.profile_search_collector import load_profiles
from ponyo_source_manager.probes import cloud_probe, http_spider_probe


def test_discovery_profiles_include_hd_cloud_and_http_rules():
    cfg_path = Path(__file__).resolve().parents[1] / "config" / "discovery_profiles.json"
    settings = load_profiles(cfg_path)
    profiles = {q["profile"] for q in settings["queries"]}
    assert "hd_4k" in profiles
    assert "cloud_4k" in profiles
    assert "http_rules" in profiles
    assert 1 <= settings["max_queries_per_run"] <= 10


def test_probe_app_ys_happy_path(monkeypatch):
    def fake_check_public(url, timeout=10.0):
        return url

    def fake_fetch(url, timeout=10.0, max_bytes=524288):
        if "wd=" in url:
            return json.dumps({"list": [{"vod_id": "42", "vod_name": "庆余年"}]})
        return json.dumps(
            {
                "list": [
                    {
                        "vod_id": "42",
                        "vod_play_url": "第1集$https://cdn.example.net/ep1.m3u8",
                    }
                ]
            }
        )

    monkeypatch.setattr(http_spider_probe.net, "check_public_url", fake_check_public)
    res = http_spider_probe.probe_app_ys(
        "https://app.example.net/api.php/v1.vod",
        fetch_text=fake_fetch,
        playback_check=lambda url, mode="fast": {"success": 1, "m3u8_ok": 1},
    )
    assert res["success"] == 1
    assert res["play_url"] == "https://cdn.example.net/ep1.m3u8"


def test_probe_xbpq_happy_path(monkeypatch):
    monkeypatch.setattr(http_spider_probe.net, "check_public_url", lambda u, timeout=10.0: u)
    ext = json.dumps({"主页url": "https://site.example.net", "搜索url": "/search/{wd}-{pg}.html"})
    res = http_spider_probe.probe_xbpq(
        ext,
        fetch_text=lambda *_a, **_kw: "<html><body>" + "vod" * 100 + "https://cdn.net/a.m3u8</body></html>",
    )
    assert res["success"] == 1
    assert res["media_hint_count"] == 1


def test_cloud_probe_extracts_shares_and_detects_expired(monkeypatch):
    monkeypatch.setattr(cloud_probe.net, "check_public_url", lambda u, timeout=8.0: u)
    live = cloud_probe.probe_cloud_source(
        {"name": "玩偶4K[盘]", "api": "csp_Wogg", "ext": "https://wogg.example.net"},
        fetch_text=lambda *_a, **_kw: "x" * 120 + " https://pan.quark.cn/s/abc123def",
    )
    assert live["success"] == 1
    assert live["share_urls_found"] == 1
    assert live["is_4k_labeled"] is True

    dead = cloud_probe.probe_cloud_source(
        {"name": "失效4K", "api": "csp_PanWebShare", "ext": "https://pan.quark.cn/s/dead123"},
        fetch_text=lambda *_a, **_kw: "该分享链接已失效，无法访问",
    )
    assert dead["success"] == 0
    assert dead["stage"] == "expired_share"


def test_cloud_probe_strips_tvbox_param_suffixes(monkeypatch):
    assert (
        cloud_probe.extract_site_base_url("http://mogg.top/$$$noproxy$$$1$$$./lib/wogg.json$$$MOGG")
        == "http://mogg.top/"
    )
    assert (
        cloud_probe.extract_site_base_url(
            json.dumps({"site": "https://tudou.lvdoui.top/$$$proxy$$$1#frag"})
        )
        == "https://tudou.lvdoui.top/"
    )
    seen_urls: list[str] = []

    def fake_check(url, timeout=8.0):
        seen_urls.append(url)
        return url

    monkeypatch.setattr(cloud_probe.net, "check_public_url", fake_check)
    res = cloud_probe.probe_cloud_source(
        {
            "name": "网盘 | 木偶哥哥[jar]",
            "api": "csp_Wobg",
            "ext": "http://mogg.top/$$$noproxy$$$1$$$./lib/wogg.json$$$MOGG",
        },
        fetch_text=lambda *_a, **_kw: "x" * 120,
    )
    assert res["success"] == 1
    assert res["target_url"] == "http://mogg.top/"
    assert seen_urls == ["http://mogg.top/"]
