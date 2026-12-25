#!/usr/bin/env python3
"""Unit tests for Batch 3 quality, HLS duration fallback, concurrency, scheduling, and DB hygiene."""

from __future__ import annotations

import importlib.util
import json
import sqlite3
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest import mock

from ponyo_source_manager import scheduler
from ponyo_source_manager.core.db import prune_old_history
from ponyo_source_manager.core.initdb import init_db
from ponyo_source_manager.core.source_filters import is_adult_source, is_maccms_http_source
from ponyo_source_manager.probes import maccms_media, media_quality

SCRIPTS_DIR = Path(__file__).resolve().parents[1] / "scripts"


def _load_script(name: str):
    path = SCRIPTS_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(f"_script_{name}", path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    return mod


def test_hsckzy_blocked_and_360_mirrors_deduped_and_csp_config_youtube_removed():
    gen = _load_script("generate_temp_subscription")
    assert is_adult_source("hsckzy.xyz", "https://hsckzy.xyz/api.php/provide/vod") is True
    assert gen._is_blocked_host("https://hsckzy.xyz/api.php/provide/vod") is True
    assert gen._is_blocked_api("csp_Config") is True
    assert gen._is_blocked_api("csp_Youtube") is True
    assert gen._is_blocked_api("csp_Wogg") is False

    sites = [
        {"key": "s0", "name": "360", "api": "https://www.360zy.com/api.php/provide/vod/"},
        {"key": "s1", "name": "360-1", "api": "https://360zy1.com/api.php/provide/vod"},
        {"key": "s5", "name": "360-5", "api": "https://360zy5.com/api.php/provide/vod"},
        {"key": "sn", "name": "360-net", "api": "https://360zy.net/api.php/provide/vod"},
        {"key": "sc", "name": "360-cj", "api": "https://caiji.360zy.com/api.php/provide/vod"},
        {"key": "s12", "name": "360-12", "api": "https://360zy12.com/api.php/provide/vod"},
        {"key": "bf", "name": "暴风", "api": "https://bfzyapi.com/api.php/provide/vod/"},
    ]
    kept = gen._apply_site_dedup(sites)
    assert [s["key"] for s in kept] == ["s0", "bf"]


def test_estimate_hls_duration_sums_extinf_and_rejects_live_without_endlist():
    master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nsub/index.m3u8\n"
    vod = (
        "#EXTM3U\n"
        "#EXTINF:10.5,\nseg1.ts\n"
        "#EXTINF:12.25,\nseg2.ts\n"
        "#EXTINF:200.0,\nseg3.ts\n"
        "#EXT-X-ENDLIST\n"
    )
    live = "#EXTM3U\n#EXTINF:4.0,\nseg1.ts\n#EXTINF:4.0,\nseg2.ts\n"

    def fake_fetch(url: str) -> str:
        if url.endswith("master.m3u8"):
            return master
        if url.endswith("sub/index.m3u8"):
            return vod
        return live

    assert media_quality.estimate_hls_duration("https://cdn.example/master.m3u8", fetch_text=fake_fetch) == 222.75
    assert media_quality.estimate_hls_duration("https://cdn.example/live.m3u8", fetch_text=fake_fetch) is None
    assert media_quality.estimate_hls_duration("https://cdn.example/video.mp4", fetch_text=fake_fetch) is None


def test_maccms_media_uses_hls_extinf_duration_fallback_and_workers(tmp_path):
    db = tmp_path / "maccms.db"
    init_db(str(db))
    con = sqlite3.connect(str(db))
    for i in (1, 2):
        ep = f"https://vod{i}.example/api.php/provide/vod/"
        m3u8 = f"https://media{i}.example/index.m3u8"
        con.execute(
            "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
            "VALUES(?,?,?,?,?,?,?,?,?)",
            (i, "b", "o", f"k{i}", f"源{i}", 1, ep, "", json.dumps({"key": f"k{i}", "api": ep})),
        )
        con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(?,?,?)", (i, f"fp{i}", "[]"))
        con.execute(
            "INSERT INTO maccms_probe_result(run_id,endpoint,keyword,search_ok,keyword_hit,detail_ok,"
            "playable_url_count,failure_stage,evidence_json,probed_at) VALUES('r',?,'熊出没',1,1,1,1,NULL,?,?)",
            (ep, json.dumps({"matched_name": "熊出没", "sample_urls": [m3u8]}), "2026-12-25T00:00:00+00:00"),
        )
    con.commit()
    con.close()

    def fake_pb(*_a, **_kw):
        return {"success": 1, "m3u8_ok": 1, "latency_ms": 200, "first_frame_ms": 150}

    def fake_ffprobe(*_a, **_kw):
        # Missing duration in format!
        return {
            "success": True,
            "streams": [{"codec_type": "video", "width": 1920, "height": 1080, "codec_name": "h264"}],
            "format": {},
        }

    with mock.patch.object(media_quality, "estimate_hls_duration", return_value=600.0):
        report = maccms_media.MacCMSMediaBridge(
            db,
            playback_check=fake_pb,
            ffprobe_runner=fake_ffprobe,
            safety_check=lambda _u: True,
        ).run(limit=10, workers=2, deadline_seconds=60.0)

    assert report["summary"]["media_passed"] == 2
    assert report["summary"]["media_failed"] == 0
    assert report["stopped_early_deadline"] is False
    con = sqlite3.connect(str(db))
    durations = [r[0] for r in con.execute("SELECT duration_s FROM media_probe").fetchall()]
    con.close()
    assert durations == [600.0, 600.0]


def test_aggregate_live_sample_routes_prefers_official_and_trusted_hosts():
    agg = _load_script("aggregate_live")
    routes = [
        ("http://1.2.3.4:9901/a.m3u8", "s1", ""),
        ("http://5.6.7.8:9901/b.m3u8", "s1", ""),
        ("https://liveop.cctv.cn/hls/cctv1.m3u8", "s1", ""),
        ("http://bp-resource-dfl.bestv.cn/148/3/video.m3u8", "s1", ""),
    ]
    picked = agg.sample_routes(routes, max_probe=2, per_source=2)
    assert [u for u, _k, _e in picked] == [
        "https://liveop.cctv.cn/hls/cctv1.m3u8",
        "http://bp-resource-dfl.bestv.cn/148/3/video.m3u8",
    ]


def test_is_maccms_http_source_handles_dirty_type_none_and_cms():
    assert is_maccms_http_source(None, "https://apiyutu.com/api.php/provide/vod/") is True
    assert is_maccms_http_source("cms", "https://example.tv/api.php/provide/vod") is True
    assert is_maccms_http_source(1, "https://bfzyapi.com/api.php/provide/vod/") is True
    assert is_maccms_http_source(3, "https://example.tv/api.php/provide/vod/") is False
    assert is_maccms_http_source(None, "https://example.tv/rule.js") is False


def test_scheduler_no_discovery_flag_and_crontab_split():
    cron = scheduler.generate_crontab("/opt/ponyo-source-manager/data/sources.db", python="/usr/bin/python3")
    assert "0 8,20,23 * * *" in cron
    assert "--phase quick --no-discovery" in cron
    assert "0 13 * * *" in cron
    assert "--phase deep" in cron


def test_prune_old_history_cleans_denied_dependency_evidence(tmp_path):
    db = tmp_path / "prune.db"
    con = sqlite3.connect(str(db))
    con.execute("CREATE TABLE list_state(fingerprint TEXT PRIMARY KEY, state TEXT)")
    con.execute(
        "CREATE TABLE dependency_asset_evidence("
        "id INTEGER PRIMARY KEY, fingerprint TEXT, effective_url TEXT, "
        "scanned_at TEXT, last_seen_at TEXT, first_seen_at TEXT)"
    )
    old_ts = (datetime.now(timezone.utc) - timedelta(days=30)).isoformat()
    con.executemany(
        "INSERT INTO list_state VALUES(?,?)",
        [("fp_deny", "deny"), ("fp_ok", "allow")],
    )
    con.executemany(
        "INSERT INTO dependency_asset_evidence(fingerprint,effective_url,scanned_at,last_seen_at,first_seen_at) "
        "VALUES(?,?,?,?,?)",
        [
            ("fp_deny", "https://a/1.jar", old_ts, old_ts, old_ts),
            ("fp_ok", "https://b/2.jar", old_ts, old_ts, old_ts),
        ],
    )
    con.commit()

    deleted = prune_old_history(con, retention_days=14, vacuum=False)
    remaining = [r[0] for r in con.execute("SELECT fingerprint FROM dependency_asset_evidence").fetchall()]
    con.close()

    assert deleted["dependency_asset_evidence"] == 1
    assert remaining == ["fp_ok"]


def test_materialize_relative_assets_prunes_404_sites(tmp_path):
    mat = _load_script("materialize_relative_assets")
    db = tmp_path / "m.db"
    init_db(str(db))
    con = sqlite3.connect(str(db))
    con.execute(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(1,'b','https://raw.example/box/m.json','dead_py','热播',3,'./py/dead.py','','{}')"
    )
    con.execute("INSERT INTO dedup_group(fingerprint,member_count,primary_raw_id,member_ids) VALUES('fp1',1,1,'[1]')")
    con.commit()
    con.close()

    sub = tmp_path / "ponyo.json"
    serve = tmp_path / "serve.json"
    sub.write_text(
        json.dumps(
            {
                "sites": [
                    {"key": "ok1", "name": "好源", "type": 1, "api": "https://ok.example/vod"},
                    {"key": "dead_py", "name": "热播", "type": 3, "api": "./py/dead.py"},
                ]
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    with mock.patch.object(mat.net, "fetch_bytes", side_effect=RuntimeError("HTTP 404")):
        res = mat.materialize(sub, str(db), tmp_path / "out", prune_failed=True, also_update=[serve])

    assert res["pruned"] == ["dead_py"]
    assert [s["key"] for s in json.loads(sub.read_text(encoding="utf-8"))["sites"]] == ["ok1"]
    assert [s["key"] for s in json.loads(serve.read_text(encoding="utf-8"))["sites"]] == ["ok1"]
