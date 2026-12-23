# -*- coding: utf-8 -*-
"""Regression tests for live host blocklist, MacCMS API cleanup, spider/drpys checks, and publish cleanup."""

from __future__ import annotations

import importlib.util
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def _load_script(name: str):
    path = ROOT / "scripts" / f"{name}.py"
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_aggregate_live_blocks_bad_hosts():
    agg = _load_script("aggregate_live")
    for bad in (
        "https://iptv.huuc.edu.cn/hls/cctv1.m3u8",
        "http://media.foo.edu.cn/live.m3u8",
        "https://zby.130519.xyz/live/cctv5.m3u8",
        "http://74.91.26.218/stream.m3u8",
        "http://69.30.245.50:8080/live.m3u8",
        "https://dash2.antik.sk/live/test.m3u8",
        "https://sub.ottiptv.cc/huyayqk.m3u",
    ):
        assert agg._is_blocked_live_host(bad), f"expected blocked: {bad}"
        assert not agg.is_trusted_host(bad), f"expected not trusted: {bad}"

    for ok in (
        "http://39.134.115.163/PLTV/88888910/224/3221225618/index.m3u8",
        "https://liveop.cctv.cn/hls/4K.m3u8",
        "https://bp-resource-dfl.bestv.cn/live.m3u8",
    ):
        assert not agg._is_blocked_live_host(ok), f"expected allowed: {ok}"
        assert agg.is_trusted_host(ok), f"expected trusted: {ok}"


def test_clean_maccms_api_url_strips_ac_param():
    gen = _load_script("generate_temp_subscription")
    assert (
        gen._clean_maccms_api_url("https://360zyzz.com/api.php/provide/vod/?ac=list")
        == "https://360zyzz.com/api.php/provide/vod/"
    )
    assert (
        gen._clean_maccms_api_url("https://example.com/api.php/provide/vod/?ac=detail&t=1")
        == "https://example.com/api.php/provide/vod/?t=1"
    )
    assert (
        gen._clean_maccms_api_url("http://127.0.0.1:5757/api/foo?ac=list&pwd=bar")
        == "http://127.0.0.1:5757/api/foo?ac=list&pwd=bar"
    )
    assert gen._clean_maccms_api_url("csp_Config") == "csp_Config"


def test_dead_maccms_and_filters(tmp_path: Path):
    gen = _load_script("generate_temp_subscription")
    assert gen._is_dead_maccms_api("https://p2100.net/api.php/provide/vod/")
    assert gen._is_dead_maccms_api("https://subocaiji.com/api.php/provide/vod/")
    assert gen._is_dead_maccms_api("https://www.wyvod.com/api.php/provide/vod/")
    assert gen._is_dead_maccms_api("https://cj.jusj.top/api.php/provide/vod/")
    assert not gen._is_dead_maccms_api("https://360zyzz.com/api.php/provide/vod/")

    drpys_dir = tmp_path / "drpys" / "js"
    drpys_dir.mkdir(parents=True)
    (drpys_dir / "有效源[优].js").write_text("// ok", encoding="utf-8")

    sites = [
        {"key": "ok_csp", "api": "csp_Jpys", "type": 3},
        {"key": "bad_csp", "api": "csp_Missing", "type": 3},
        {"key": "custom_jar_csp", "api": "csp_Wogg", "type": 3, "jar": "https://api.ponyo.fun/assets/jar/x.jar"},
        {"key": "ok_ds", "api": "http://127.0.0.1:5757/api/%E6%9C%89%E6%95%88%E6%BA%90%5B%E4%BC%98%5D?pwd=x", "type": 4},
        {"key": "bad_ds", "api": "http://127.0.0.1:5757/api/missing_mod?pwd=x", "type": 4},
        {"key": "maccms", "api": "https://360zyzz.com/api.php/provide/vod/", "type": 1},
    ]
    kept, drop_csp, drop_drpys = gen._filter_invalid_csp_and_drpys(sites, {"Jpys"}, drpys_dir)
    assert [s["key"] for s in kept] == ["ok_csp", "custom_jar_csp", "ok_ds", "maccms"]
    assert drop_csp == ["bad_csp(csp_Missing)"]
    assert drop_drpys == ["bad_ds(missing_mod)"]


def test_filter_lives_and_clean_parses():
    gen = _load_script("generate_temp_subscription")
    lives = [
        {"name": "聚合直播", "url": "https://api.ponyo.fun/aggregated-live.m3u"},
        {"name": "虎牙一起看", "url": "https://sub.ottiptv.cc/huyayqk.m3u"},
        {"name": "斗鱼一起看", "url": "https://sub.ottiptv.cc/douyuyqk.m3u"},
        {"name": "B站直播", "url": "https://sub.ottiptv.cc/bililive.m3u"},
        {"name": "YY轮播", "url": "https://sub.ottiptv.cc/yylunbo.m3u"},
    ]
    assert [x["name"] for x in gen._filter_lives(lives)] == ["聚合直播"]

    parses = [
        {"name": "Ponyo解析", "url": "https://api.ponyo.fun/jx/parse?url="},
        {"name": "重复", "url": "https://api.ponyo.fun/jx/parse?url="},
        {"name": "8090", "url": "https://www.8090.la/lander?url="},
        {"name": "无上", "url": "https://mfjx.iwsyy.xyz/?url="},
        {"name": "咸鱼", "url": "https://jx.xyflv.cc/?url="},
    ]
    assert [x["name"] for x in gen._clean_parses(parses)] == ["Ponyo解析", "咸鱼"]
