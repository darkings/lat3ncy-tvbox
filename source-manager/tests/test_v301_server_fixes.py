#!/usr/bin/env python3
"""Unit tests for v3.0.1 server publish, dedup, loopback, adult, and live MP4 fixes."""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

from ponyo_source_manager.core.source_filters import is_adult_source
from ponyo_source_manager.scheduler import STAGE_TIMEOUTS

SCRIPTS_DIR = Path(__file__).resolve().parent.parent / "scripts"


def _load_script(name: str):
    path = SCRIPTS_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(f"_script_{name}", path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    return mod


def test_adult_and_blocked_hosts():
    gts = _load_script("generate_temp_subscription")
    assert is_adult_source("杏吧视频", "https://example.com/api.php/provide/vod/") is True
    assert is_adult_source("正常源", "https://xingba222.com/api.php/provide/vod/") is True
    assert is_adult_source("正常源", "https://jipinvip.com/api.php/provide/vod/") is True
    assert is_adult_source("正常源", "https://mujiziyuan07.com/api.php/provide/vod/") is True
    assert is_adult_source("鲨鱼资源·直连", "http://shayuapi.com/api.php/provide/vod/") is True

    assert gts._is_blocked_host("https://xingba222.com/api.php/provide/vod/") is True
    assert gts._is_blocked_host("http://shayuapi.com/api.php/provide/vod/") is True
    assert gts._is_blocked_host("https://19q.cc/api.php/provide/vod") is True
    assert gts._is_blocked_host("https://sub.jipinvip.com/api.php/provide/vod/") is True
    assert gts._is_blocked_host("https://mujiziyuan00.com/api.php/provide/vod/") is True
    assert gts._is_blocked_host("https://hgyx.vip/api.php/provide/vod/") is True
    assert gts._is_blocked_host("https://demo.agentos-app.run/api.php/provide/vod/") is True
    assert gts._is_blocked_host("https://bfzyapi.com/api.php/provide/vod/") is False


def test_loopback_api_detection_and_daily_publish_validate():
    gts = _load_script("generate_temp_subscription")
    dp = _load_script("daily_publish")

    assert gts._is_loopback_api("http://127.0.0.1:5757/api/奇珍异兽[官]?pwd=abc") is True
    assert gts._is_loopback_api("http://localhost:5757/api/test") is True
    assert gts._is_loopback_api("https://api.ponyo.fun/ponyo.json") is False
    assert gts._is_loopback_api("csp_Wogg") is False

    # Reject loopback API
    with pytest.raises(RuntimeError, match="本机不可达 api"):
        dp.validate({"sites": [{"name": "奇珍异兽", "type": 4, "api": "http://127.0.0.1:5757/api/x"}]})

    # Reject non-int type
    with pytest.raises(RuntimeError, match="非法 type"):
        dp.validate({"sites": [{"name": "坏源", "type": "cms", "api": "https://bfzyapi.com/api.php/provide/vod/"}]})

    # Accept valid site
    desc = dp.validate({"sites": [{"name": "暴风", "type": 1, "api": "https://bfzyapi.com/api.php/provide/vod/"}]})
    assert "总源 1" in desc


def test_mirror_site_groups_and_from_flag_dedup():
    gts = _load_script("generate_temp_subscription")
    sites = [
        {"key": "hh1", "name": "豪华", "api": "https://hhzyapi.com/api.php/provide/vod/?from=hhm3u8"},
        {"key": "hh2", "name": "火狐", "api": "https://huohuzy.com/api.php/provide/vod/"},
        {"key": "hh3", "name": "同flag", "api": "https://other-mirror.example/api.php/provide/vod/?from=hhm3u8"},
        {"key": "js1", "name": "极速", "api": "https://jszyapi.com/api.php/provide/vod/"},
        {"key": "js2", "name": "极速2", "api": "https://jisuzy1.com/api.php/provide/vod/"},
        {"key": "ok1", "name": "量子", "api": "https://cj.lziapi.com/api.php/provide/vod/?from=lzm3u8"},
        {"key": "ok2", "name": "非凡", "api": "https://cj.ffzyapi.com/api.php/provide/vod/from/ffm3u8/"},
    ]
    kept = gts._apply_site_dedup(sites)
    assert [s["key"] for s in kept] == ["hh1", "js1", "ok1", "ok2"]


def test_clean_name_and_type_normalization():
    gts = _load_script("generate_temp_subscription")
    assert gts.clean_name("金鹰(12万)·382ms") == "金鹰"
    assert gts.clean_name("极速资源（5万+） 120ms") == "极速资源"
    assert gts.clean_name("暴风 |") == "暴风"
    assert gts.clean_name("量子 ｜") == "量子"
    assert gts.normalize_name("暴风 |", False) == ("暴风", "暴风")
    assert gts.normalize_name("量子 |", False) == ("量子", "量子")

    s1 = {"type": "cms", "api": "https://example.com/api.php/provide/vod/"}
    gts._normalize_site_type(s1)
    assert s1["type"] == 1

    s2 = {"type": None, "api": "https://example.com/api.php/provide/vod/at/xml/"}
    gts._normalize_site_type(s2)
    assert s2["type"] == 0

    s3 = {"type": "cms", "api": "csp_Wogg"}
    gts._normalize_site_type(s3)
    assert s3["type"] == 3


def test_aggregate_live_rejects_disguised_mp4(monkeypatch):
    al = _load_script("aggregate_live")

    class _FakeResp:
        def __init__(self, ctype: str, body: bytes):
            self.headers = {"Content-Type": ctype}
            self._body = body

        def read(self, n: int = -1) -> bytes:
            return self._body[:n] if n >= 0 else self._body

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    import urllib.request

    # Disguised .php returning video/mp4 ftypisom
    monkeypatch.setattr(
        urllib.request,
        "urlopen",
        lambda req, timeout=5: _FakeResp("video/mp4", b"\x00\x00\x00\x18ftypisom\x00\x00\x02\x00"),
    )
    ok, reason = al._probe_stream_header("http://8.138.7.223/tv/api.php?id=hnws4k")
    assert ok is False
    assert "video/mp4" in reason

    # Probe route drops it cleanly
    monkeypatch.setattr(al.playback, "verify_playback", lambda url: {"success": 1, "latency_ms": 120})
    assert al.probe_route("http://8.138.7.223/tv/api.php?id=hnws4k", "#EXTINF:-1,HNWS4K") is None

    # Real HLS stream passes
    monkeypatch.setattr(
        urllib.request,
        "urlopen",
        lambda req, timeout=5: _FakeResp("application/vnd.apple.mpegurl", b"#EXTM3U\n#EXT-X-VERSION:3\n"),
    )
    ok2, _ = al._probe_stream_header("https://example.com/live/cctv1.m3u8")
    assert ok2 is True


def test_scheduler_stage_timeouts_include_scan_security_full():
    assert STAGE_TIMEOUTS["scan_security_full"] >= 3600.0
    assert STAGE_TIMEOUTS["drpy_test"] >= 3600.0
