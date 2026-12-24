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


def test_site_dedup_expanded_groups_and_generic_hosts():
    gen = _load_script("generate_temp_subscription")
    sites = [
        {"key": "lz1", "api": "https://cj.lziapi.com/api.php/provide/vod/"},
        {"key": "lz2", "api": "https://lzizy1.com/api.php/provide/vod/"},
        {"key": "lz3", "api": "https://lzizy8.com/api.php/provide/vod/"},
        {"key": "bf1", "api": "https://bfzyapi.com/api.php/provide/vod/"},
        {"key": "bf2", "api": "https://apibfzy.com/api.php/provide/vod/"},
        {"key": "bf3", "api": "https://bf.xoxowin86cisyap.com/api.php/provide/vod/"},
        {"key": "dt1", "api": "https://caiji.dyttzyapi.com/api.php/provide/vod/"},
        {"key": "dt2", "api": "https://dyttzy5.tv/api.php/provide/vod/"},
        {"key": "jj1", "api": "https://caiji.jjzyapi.com/api.php/provide/vod/"},
        {"key": "jj2", "api": "https://api.juliang.live/api.php/provide/vod/"},
        {"key": "mj1", "api": "https://mujiziyuan00.com/api.php/provide/vod/"},
        {"key": "mj2", "api": "https://mujiziyuan07.com/api.php/provide/vod/"},
        {"key": "unlisted1", "api": "https://www.custom-zy.example/api.php/provide/vod/"},
        {"key": "unlisted2", "api": "https://custom-zy.example/api.php/provide/vod/from/m3u8/"},
    ]
    kept = gen._apply_site_dedup(sites)
    assert [s["key"] for s in kept] == ["lz1", "bf1", "dt1", "jj1", "mj1", "unlisted1"]


def test_dead_maccms_and_exempt_keys_updated():
    gen = _load_script("generate_temp_subscription")
    assert "本地" not in gen.EXEMPT_KEYS
    for dead in (
        "https://cmsyun2.qijiyun.vip/api.php/provide/vod/",
        "https://hongniuzy2.com/api.php/provide/vod/",
        "https://api.apibdzy.com/api.php/provide/vod/",
    ):
        assert gen._is_dead_maccms_api(dead), f"expected dead: {dead}"


def test_adult_filtering_and_category_taxonomy():
    from ponyo_source_manager.publishing import category_taxonomy as ct
    from ponyo_source_manager.publishing import generate_subscription as gs

    tx = ct.load_taxonomy()
    deny = [str(x) for x in tx["adult_deny"]]
    assert "写真" in deny and "热舞" in deny and "擦边" in deny
    assert ct.normalize_category_name("写真热舞", tx) is None

    assert gs._is_adult_source("🔞黄色仓库", "k1", deny, "https://example.com/api")
    assert gs._is_adult_source("普通名", "k2", deny, "https://fqzy.me/api.php/provide/vod/")
    assert gs._is_adult_source("普通名", "k3", deny, "https://hsckzy.vip/api.php/provide/vod/")
    assert gs._is_adult_source("普通名", "k4", deny, "https://slapibf.com/api.php/provide/vod/")
    assert not gs._is_adult_source("WebDAV网盘", "dav", deny, "https://dav.example.com/api")

    # 电影片/综艺片/动漫片 stays top-level; short-drama sub-categories fold under 短剧
    for top in ("电影片", "综艺片", "动漫片"):
        assert not gs._is_sub_name(top, tx), f"expected top-level: {top}"
    for sub in ("女恋总裁", "都市脑洞", "闪婚离婚", "现代言情", "反转爽文"):
        assert gs._is_sub_name(sub, tx), f"expected sub-category: {sub}"


def test_aggregate_live_rejects_vod_and_stale_playlists():
    agg = _load_script("aggregate_live")
    for bad in (
        "https://go.bkpcp.top/live/cctv1.m3u8",
        "https://t.061899.xyz/live/cctv2.m3u8",
        "http://148.135.93.213/live/cctv3.m3u8",
        "https://xykt-fix.github.io/iptv/live.m3u8",
        "https://txmov2.a.kwimgs.com/upic/2023/01/26/foo.mp4",
    ):
        assert agg._is_blocked_live_host(bad), f"expected blocked: {bad}"
        assert not agg.is_trusted_host(bad), f"expected not trusted: {bad}"

    assert agg._is_static_vod_url("https://example.com/movie/a.mp4?token=1")
    assert not agg._is_static_vod_url("https://example.com/live/cctv1.m3u8")

    assert agg._is_stale_or_vod_playlist("#EXTM3U\n#EXT-X-ENDLIST\n")
    assert agg._is_stale_or_vod_playlist(
        "#EXTM3U\n#EXT-X-PROGRAM-DATE-TIME:2023-01-19T10:42:28+0800\n"
    )
    assert not agg._is_stale_or_vod_playlist(
        "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:100\n"
    )


def test_jx_parse_media_usable_direct(monkeypatch):
    import io
    import urllib.error

    jx = _load_script("jx_parse_server")
    assert not jx._media_usable("https://cntv-203.m1907.top/abc/video.mp4")

    class _FakeResp(io.BytesIO):
        def __init__(self, status: int, headers: dict[str, str], body: bytes):
            super().__init__(body)
            self.status = status
            self.headers = headers

        def getcode(self):
            return self.status

        def __enter__(self):
            return self

        def __exit__(self, exc_type, exc, tb):
            return False

    # 32-byte text/plain decoy -> reject
    monkeypatch.setattr(
        jx.urllib.request,
        "urlopen",
        lambda req, timeout=5: _FakeResp(200, {"Content-Type": "text/plain", "Content-Length": "32"}, b"x" * 32),
    )
    assert not jx._media_usable("https://cdn.example.com/decoy.mp4")

    # HTTP 403 -> reject
    def _raise_403(req, timeout=5):
        raise urllib.error.HTTPError(req.full_url, 403, "Forbidden", {}, None)

    monkeypatch.setattr(jx.urllib.request, "urlopen", _raise_403)
    assert not jx._media_usable("https://cdn.example.com/forbidden.mp4")

    # Real mp4 stream -> accept
    monkeypatch.setattr(
        jx.urllib.request,
        "urlopen",
        lambda req, timeout=5: _FakeResp(
            206,
            {"Content-Type": "video/mp4", "Content-Range": "bytes 0-2047/10485760"},
            b"\x00\x00\x00\x18ftypmp42" + b"\x00" * 64,
        ),
    )
    assert jx._media_usable("https://cdn.example.com/real.mp4")


def test_aggregate_live_segment_realtime_gate(monkeypatch):
    import urllib.request

    agg = _load_script("aggregate_live")
    playlist = (
        "#EXTM3U\n"
        "#EXT-X-VERSION:3\n"
        "#EXT-X-TARGETDURATION:3\n"
        "#EXTINF:3.0,\n"
        "seg_1.ts\n"
        "#EXTINF:3.0,\n"
        "seg_2.ts\n"
    )

    class _FastResp:
        def read(self, n=-1):
            if not hasattr(self, "_done"):
                self._done = True
                return b"TSDATA" * 100
            return b""

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    monkeypatch.setattr(urllib.request, "urlopen", lambda req, timeout=5: _FastResp())
    ok, reason = agg._probe_segment_realtime_ok("https://live.example.com/pl.m3u8", playlist, timeout=6.0)
    assert ok, f"expected fast segment to pass, got: {reason}"

    class _SlowResp:
        def __init__(self):
            self.calls = 0

        def read(self, n=-1):
            self.calls += 1
            if self.calls == 1:
                return b"A" * 1024
            return b""

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    ticks = iter([100.0, 103.5, 103.6, 200.0, 200.1])
    monkeypatch.setattr(agg.time, "monotonic", lambda: next(ticks))
    monkeypatch.setattr(urllib.request, "urlopen", lambda req, timeout=5: _SlowResp())
    ok_slow, reason_slow = agg._probe_segment_realtime_ok("https://live.example.com/pl.m3u8", playlist, timeout=6.0)
    assert not ok_slow and "segment_too_slow" in reason_slow

    def _timeout(req, timeout=5):
        raise TimeoutError("timed out")

    monkeypatch.setattr(urllib.request, "urlopen", _timeout)
    ok_to, reason_to = agg._probe_segment_realtime_ok("https://live.example.com/pl.m3u8", playlist, timeout=6.0)
    assert not ok_to and "segment_timeout_or_error" in reason_to
