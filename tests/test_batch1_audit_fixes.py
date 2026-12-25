# -*- coding: utf-8 -*-
"""Regression tests for Batch 1 server source-manager audit fixes."""

from __future__ import annotations

import importlib.util
import json
import sqlite3
from pathlib import Path
from unittest import mock

from ponyo_source_manager.core.db import prune_old_history, utc_cutoff_iso, utc_now_iso
from ponyo_source_manager.core.initdb import init_db
from ponyo_source_manager.discovery import maccms_collector
from ponyo_source_manager.probes import coverage_scheduler, drpy_runner, maccms_media

ROOT = Path(__file__).resolve().parent.parent


def _load_script(name: str):
    path = ROOT / "scripts" / f"{name}.py"
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_coverage_scheduler_prioritizes_two_slot_sources_over_zero_slot():
    zero_fps = [f"zero-{i:03d}" for i in range(20)]
    two_slot_fps = ["two-a", "two-b", "two-c"]
    covered = {fp: {"morning", "noon"} for fp in two_slot_fps}
    all_fps = zero_fps + two_slot_fps

    plan = coverage_scheduler.plan_round(covered, all_fps, "evening", budget=5)
    assert set(two_slot_fps).issubset(set(plan["selected"]))
    assert plan["selected"][:3] == two_slot_fps


def test_maccms_collector_skips_private_and_loopback_endpoints(tmp_path: Path):
    db = tmp_path / "m.db"
    init_db(db)
    con = sqlite3.connect(db)
    con.executemany(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(?,?,?,?,?,?,?,?,?)",
        [
            (1, "b", "o", "k1", "LAN", 1, "http://192.168.31.55:7777/api.php/provide/vod/", "", "{}"),
            (2, "b", "o", "k2", "Loop", 1, "http://127.0.0.1:8080/api.php/provide/vod/", "", "{}"),
            (3, "b", "o", "k3", "Local", 1, "http://tvbox.local/api.php/provide/vod/", "", "{}"),
            (4, "b", "o", "k4", "Public", 1, "https://pub.example.com/api.php/provide/vod/", "", "{}"),
        ],
    )
    con.commit()
    con.close()

    endpoints = maccms_collector.load_endpoints_from_db(db)
    assert endpoints == ["https://pub.example.com/api.php/provide/vod/"]


def test_maccms_media_filters_ssrf_and_prefers_ready_candidates(tmp_path: Path):
    db = tmp_path / "mm.db"
    init_db(db)
    now = utc_now_iso()
    con = sqlite3.connect(db)
    con.executemany(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(?,?,?,?,?,?,?,?,?)",
        [
            (1, "b", "o", "k1", "SSRF", 1, "https://ssrf.example/api.php/provide/vod/", "", "{}"),
            (2, "b", "o", "k2", "Miss", 1, "https://miss.example/api.php/provide/vod/", "", "{}"),
            (3, "b", "o", "k3", "Ready", 1, "https://ready.example/api.php/provide/vod/", "", "{}"),
        ],
    )
    con.executemany(
        "INSERT INTO norm_source(raw_id,fingerprint,required_urls,jar_md5) VALUES(?,?,?,?)",
        [
            (1, "fp-ssrf", "[]", ""),
            (2, "fp-miss", "[]", ""),
            (3, "fp-ready", "[]", ""),
        ],
    )
    con.executemany(
        "INSERT INTO maccms_probe_result("
        "run_id,endpoint,keyword,search_ok,keyword_hit,detail_ok,playable_url_count,failure_stage,evidence_json,probed_at"
        ") VALUES(?,?,?,?,?,?,?,?,?,?)",
        [
            ("r", "https://ssrf.example/api.php/provide/vod/", "庆余年", 0, 0, 0, 0, "ssrf", "{}", now),
            ("r", "https://miss.example/api.php/provide/vod/", "庆余年", 1, 0, 0, 0, "keyword_miss", "{}", now),
            (
                "r",
                "https://ready.example/api.php/provide/vod/",
                "庆余年",
                1,
                1,
                1,
                2,
                None,
                json.dumps({"sample_urls": ["https://cdn.example/1.m3u8"]}),
                now,
            ),
        ],
    )
    con.commit()
    con.close()

    cands = maccms_media.load_candidates(db)
    assert [c.fingerprint for c in cands] == ["fp-ready", "fp-miss"]


def test_prune_old_history_cleans_dependency_asset_evidence_keeping_latest(tmp_path: Path):
    db = tmp_path / "prune.db"
    init_db(db)
    old_ts = utc_cutoff_iso(days=30)
    new_ts = utc_now_iso()
    con = sqlite3.connect(db)
    con.executemany(
        "INSERT INTO dependency_asset_evidence("
        "fingerprint,config_origin,source_field,effective_url,asset_type,resolution_status,"
        "fetch_status,validation_status,first_seen_at,last_seen_at,scanned_at"
        ") VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        [
            ("fp1", "o1", "jar", "https://a/1.jar", "jar", "resolved", "fetched", "verified", old_ts, old_ts, old_ts),
            ("fp1", "o2", "jar", "https://a/1.jar", "jar", "resolved", "fetched", "verified", old_ts, old_ts, new_ts),
            ("fp2", "o1", "jar", "https://b/2.jar", "jar", "resolved", "failed", "fetch_error", old_ts, old_ts, old_ts),
        ],
    )
    con.commit()

    deleted = prune_old_history(con, retention_days=14, vacuum=False)
    assert deleted["dependency_asset_evidence"] == 1
    remaining = con.execute(
        "SELECT fingerprint, scanned_at FROM dependency_asset_evidence ORDER BY fingerprint"
    ).fetchall()
    con.close()
    assert remaining == [("fp1", new_ts), ("fp2", old_ts)]


def test_drpy_runner_respects_soft_deadline(tmp_path: Path):
    db = tmp_path / "d.db"
    init_db(db)
    con = sqlite3.connect(db)
    con.executemany(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(?,?,?,?,?,?,?,?,?)",
        [
            (1, "b", "o", "k1", "S1", 3, "drpy2.js", "https://a.example/s1.js", json.dumps({"api": "drpy2.js", "ext": "https://a.example/s1.js"})),
            (2, "b", "o", "k2", "S2", 3, "drpy2.js", "https://a.example/s2.js", json.dumps({"api": "drpy2.js", "ext": "https://a.example/s2.js"})),
        ],
    )
    con.executemany(
        "INSERT INTO norm_source(raw_id,fingerprint,required_urls,jar_md5) VALUES(?,?,?,?)",
        [(1, "fp1", "[]", ""), (2, "fp2", "[]", "")],
    )
    con.commit()
    con.close()

    kw_path = tmp_path / "kw.json"
    kw_path.write_text(json.dumps(["庆余年", "流浪地球", "熊出没"]), encoding="utf-8")
    ticks = iter([0.0, 0.0, 100.0, 100.0])
    with mock.patch.object(drpy_runner.time, "monotonic", side_effect=lambda: next(ticks, 100.0)), \
         mock.patch.object(drpy_runner, "classify_drpy_route", return_value={"route": drpy_runner.DRPY_EXECUTION_ROUTE, "content_lane": "general"}), \
         mock.patch.object(drpy_runner, "select_rule_path", return_value="https://a.example/s1.js"), \
         mock.patch.object(drpy_runner, "run_full_chain", return_value=[{"test_type": "search", "keyword": "k", "success": 1}]):
        summary = drpy_runner.run_batch_test(
            db, kw_path, report_path=tmp_path / "r.json", deadline_seconds=10.0
        )
    assert summary["stopped_early_deadline"] is True
    assert summary["tested"] == 1


def test_probe_live_url_has_channels_rejects_empty_m3u():
    gen = _load_script("generate_temp_subscription")

    class _FakeResp:
        def __init__(self, text: str, status: int = 200):
            self._data = text.encode("utf-8")
            self.status = status

        def read(self, _n: int = -1) -> bytes:
            return self._data

        def __enter__(self):
            return self

        def __exit__(self, *_a):
            return False

    empty_m3u = '#EXTM3U x-tvg-url="https://example.com/epg.xml"\n'
    with mock.patch.object(gen.urllib.request, "urlopen", return_value=_FakeResp(empty_m3u)):
        assert gen._probe_live_url_has_channels("https://example.com/empty.m3u") is False

    good_m3u = "#EXTM3U\n" + "\n".join(
        f"#EXTINF:-1,CH{i}\nhttps://cdn.example/{i}.m3u8" for i in range(6)
    )
    with mock.patch.object(gen.urllib.request, "urlopen", return_value=_FakeResp(good_m3u)):
        assert gen._probe_live_url_has_channels("https://example.com/good.m3u") is True


def test_aggregate_live_drops_slow_candidate():
    agg = _load_script("aggregate_live")
    url = "http://8.138.7.223/tv/api.php?id=hnws4k"
    with mock.patch.object(agg.playback, "verify_playback", return_value={"success": 0, "latency_ms": 16011}):
        assert agg.probe_route(url, "#EXTINF:-1,湖南卫视", max_latency_ms=5000) is None


def test_probe_cms_uses_android_okhttp_ua_and_rejects_403():
    import urllib.error

    gen = _load_script("generate_temp_subscription")
    captured_headers: list[dict[str, str]] = []

    class _FakeJsonResp:
        status = 200

        def read(self, _n: int = -1) -> bytes:
            return b'{"code":1,"class":[]}'

        def __enter__(self):
            return self

        def __exit__(self, *_a):
            return False

    def _fake_403(req, timeout=6):
        captured_headers.append(dict(req.header_items()))
        raise urllib.error.HTTPError(req.full_url, 403, "Forbidden", {}, None)

    with mock.patch.object(gen.urllib.request, "urlopen", side_effect=_fake_403):
        is_dead, is_json, err = gen._probe_cms_status_and_format("https://yhzy.cc/api.php/provide/vod/")
    assert is_dead is True
    assert is_json is False
    assert err == "HTTP 403 (okhttp/3.15)"
    assert captured_headers[-1].get("User-agent") == "okhttp/3.15"

    def _fake_ok(req, timeout=6):
        captured_headers.append(dict(req.header_items()))
        return _FakeJsonResp()

    with mock.patch.object(gen.urllib.request, "urlopen", side_effect=_fake_ok):
        is_dead, is_json, err = gen._probe_cms_status_and_format("https://ok.example/api.php/provide/vod/")
    assert is_dead is False
    assert is_json is True
    assert err is None
    assert captured_headers[-1].get("User-agent") == "okhttp/3.15"


def test_scheduler_deep_deadlines_fit_within_90m_window():
    from ponyo_source_manager import scheduler

    calls: dict[str, list[str]] = {}

    def _fake_run(args, name, recorder=None, timeout_seconds=None):
        calls[name] = list(args)
        return {"returncode": 0, "output": "", "duration_ms": 0, "error": None}

    with mock.patch.dict("os.environ", {}, clear=False) as env:
        env.pop("PONYO_DRPY_DEADLINE_SECONDS", None)
        env.pop("PONYO_SCAN_FETCH_DEADLINE_SECONDS", None)
        with mock.patch.object(scheduler, "check_env"), \
             mock.patch.object(scheduler, "_run_subprocess", side_effect=_fake_run):
            scheduler.run_deep("dummy.db", run_discovery=False)

    drpy_args = calls["drpy_test"]
    assert drpy_args[drpy_args.index("--deadline-seconds") + 1] == "1800"
    scan_args = calls["scan_security_full"]
    assert scan_args[scan_args.index("--fetch-deadline") + 1] == "1500"


def test_aggregate_live_blocks_eu_cdn_redge():
    agg = _load_script("aggregate_live")
    url = "https://r.eu.cdn-redge.media/livehls/oeu/mt/live/cctv_4/live.livx/playlist.m3u8"
    assert agg._is_blocked_live_host(url) is True
    with mock.patch.object(agg.playback, "verify_playback") as vp:
        assert agg.probe_route(url, "#EXTINF:-1,CCTV4") is None
        vp.assert_not_called()


def test_aggregate_live_segment_realtime_strict_ratio_and_fail_closed():
    agg = _load_script("aggregate_live")
    master = (
        "#EXTM3U\n"
        "#EXT-X-STREAM-INF:BANDWIDTH=3000000\n"
        "sub.m3u8\n"
    )
    with mock.patch.object(agg.net, "fetch_text", side_effect=RuntimeError("timeout")):
        ok, reason = agg._probe_segment_realtime_ok("https://example.com/master.m3u8", master)
        assert ok is False and reason == "sub_playlist_fetch_failed"

    with mock.patch.object(agg.net, "fetch_text", return_value=""):
        ok, reason = agg._probe_segment_realtime_ok("https://example.com/master.m3u8", master)
        assert ok is False and reason == "sub_playlist_empty"

    class _FakeSegResp:
        def __init__(self):
            self._chunks = [b"x" * 1024, b""]

        def read(self, _n: int = -1) -> bytes:
            return self._chunks.pop(0)

        def __enter__(self):
            return self

        def __exit__(self, *_a):
            return False

    pl_2s = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nseg1.ts\n"
    ticks_slow = iter([0.0, 0.2, 1.6])
    with mock.patch("urllib.request.urlopen", return_value=_FakeSegResp()), \
         mock.patch.object(agg.time, "monotonic", side_effect=lambda: next(ticks_slow, 1.6)):
        ok, reason = agg._probe_segment_realtime_ok("https://example.com/live.m3u8", pl_2s)
        assert ok is False and "segment_too_slow" in reason

    pl_4s = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg1.ts\n"
    ticks_fast = iter([0.0, 0.2, 0.5])
    with mock.patch("urllib.request.urlopen", return_value=_FakeSegResp()), \
         mock.patch.object(agg.time, "monotonic", side_effect=lambda: next(ticks_fast, 0.5)):
        ok, reason = agg._probe_segment_realtime_ok("https://example.com/live.m3u8", pl_4s)
        assert ok is True and reason == ""


def test_probe_stream_header_uses_okhttp_and_fails_closed_on_timeout_or_403():
    import urllib.error

    agg = _load_script("aggregate_live")
    captured_headers: list[dict[str, str]] = []

    def _fake_timeout(req, timeout=5):
        captured_headers.append(dict(req.header_items()))
        raise TimeoutError("timed out")

    with mock.patch("urllib.request.urlopen", side_effect=_fake_timeout):
        ok, reason = agg._probe_stream_header("http://223.78.65.165:9901/tsfile/live/0006_1.m3u8")
    assert ok is False
    assert reason == "okhttp_probe_failed:TimeoutError"
    assert captured_headers[-1].get("User-agent") == "okhttp/3.15"
    assert "Range" not in captured_headers[-1]

    def _fake_403(req, timeout=5):
        captured_headers.append(dict(req.header_items()))
        raise urllib.error.HTTPError(req.full_url, 403, "Forbidden", {}, None)

    with mock.patch("urllib.request.urlopen", side_effect=_fake_403):
        ok, reason = agg._probe_stream_header("http://example.com/live.m3u8")
    assert ok is False
    assert reason == "okhttp_http_403"

    class _FakeM3uResp:
        status = 200
        headers = {"Content-Type": "application/vnd.apple.mpegurl"}

        def read(self, _n: int = -1) -> bytes:
            return b"#EXTM3U\n#EXT-X-VERSION:3\n"

        def __enter__(self):
            return self

        def __exit__(self, *_a):
            return False

    with mock.patch("urllib.request.urlopen", return_value=_FakeM3uResp()):
        ok, reason = agg._probe_stream_header("http://bp-resource-dfl.bestv.cn/148/3/video.m3u8")
    assert ok is True
    assert reason == ""
