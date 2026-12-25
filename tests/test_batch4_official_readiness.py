#!/usr/bin/env python3
"""Unit tests for Batch 4: spider.jar MD5 sync, official 29-source bootstrap,
playback hls_duration_s propagation, rolling maccms_media pool, and deny candidate_version cleanup.
"""

from __future__ import annotations

import hashlib
import importlib.util
import json
import sqlite3
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest import mock

from ponyo_source_manager.core.db import prune_old_history
from ponyo_source_manager.core.initdb import init_db
from ponyo_source_manager.probes import maccms_media, media_quality, playback
from ponyo_source_manager.scoring import promote_demote

SCRIPTS_DIR = Path(__file__).resolve().parents[1] / "scripts"


def _load_script(name: str):
    path = SCRIPTS_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(f"_script_{name}", path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    return mod


def test_sync_spider_jar_md5_stamps_actual_disk_md5(tmp_path):
    gen = _load_script("generate_temp_subscription")
    jar_dir = tmp_path / "data" / "approved-assets" / "jar"
    jar_dir.mkdir(parents=True)
    payload = b"PK\x03\x04fake-spider-jar-bytes"
    (jar_dir / "spider.jar").write_bytes(payload)
    expected_md5 = hashlib.md5(payload).hexdigest()

    result = {"spider": "https://api.ponyo.fun/assets/jar/spider.jar;md5;deadbeef"}
    synced = gen._sync_spider_jar_md5(result, tmp_path)
    assert synced == expected_md5
    assert result["spider"] == f"https://api.ponyo.fun/assets/jar/spider.jar;md5;{expected_md5}"


def test_generate_temp_subscription_blocks_test_fixture_and_dedups_tianya_and_ipv6_live():
    gen = _load_script("generate_temp_subscription")
    assert "public_domain_movies" in gen.BLOCKED_KEYS

    kept = gen._apply_site_dedup(
        [
            {"key": "t1", "name": "天涯", "api": "https://tyyszy.com/api.php/provide/vod/"},
            {"key": "t2", "name": "天涯API", "api": "https://tyyszyapi.com/api.php/provide/vod"},
            {"key": "bf", "name": "暴风", "api": "https://bfzyapi.com/api.php/provide/vod/"},
        ]
    )
    assert [s["key"] for s in kept] == ["t1", "bf"]

    lives = gen._filter_lives(
        [
            {"name": "聚合直播", "url": "https://api.ponyo.fun/aggregated-live.m3u"},
            {"name": "范明明（需开启V6网络）", "url": "https://nos.netease.com/ysf/test.m3u"},
        ]
    )
    assert [l["name"] for l in lives] == ["聚合直播"]


def test_promote_demote_bootstrap_fills_quota_while_normal_respects_daily_cap(tmp_path):
    db = tmp_path / "boot.db"
    init_db(str(db))
    now_dt = datetime.now(timezone.utc)
    now = now_dt.isoformat()
    old_ts = (now_dt - timedelta(days=9)).isoformat()
    con = sqlite3.connect(str(db))
    for i in range(5):
        rid = i + 1
        fp = f"fp_good_{i}"
        con.execute(
            "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
            "VALUES(?,?,?,?,?,?,?,?,?)",
            (rid, "b", "o", f"k{i}", f"优质源{i}", 1, f"https://s{i}.example/vod", "", "{}"),
        )
        con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(?,?,'[]')", (rid, fp))
        con.execute(
            "INSERT INTO score_snapshot(fingerprint,timeslot,total_score,hard_pass,scored_at) VALUES(?,'daily',95,1,?)",
            (fp, old_ts),
        )
        con.execute(
            "INSERT INTO score_snapshot(fingerprint,timeslot,total_score,hard_pass,scored_at) VALUES(?,'daily',96,1,?)",
            (fp, now),
        )
        for slot in ("morning", "noon", "evening"):
            con.execute(
                "INSERT INTO conn_probe(fingerprint,target_url,timeslot,ok,probed_at) VALUES(?,?,?,1,?)",
                (fp, f"https://s{i}.example/vod", slot, now),
            )
    con.commit()
    con.close()

    normal = promote_demote.run_promote_demote(str(db), now=now, bootstrap=False)
    assert normal["promoted"] == 3

    boot = promote_demote.run_promote_demote(str(db), now=now, bootstrap=True)
    assert boot["promoted"] == 2

    con = sqlite3.connect(str(db))
    allow_cnt = con.execute("SELECT COUNT(*) FROM list_state WHERE state='allow'").fetchone()[0]
    con.close()
    assert allow_cnt == 5


def test_playback_exposes_hls_duration_s_and_maccms_media_rolling_pool_uses_it(tmp_path):
    vod_m3u8 = (
        "#EXTM3U\n"
        "#EXTINF:10.0,\nseg1.ts\n"
        "#EXTINF:240.5,\nseg2.ts\n"
        "#EXT-X-ENDLIST\n"
    )

    def fake_fetch(url, _headers, is_bytes=False, **_kw):
        if is_bytes:
            return b"\x47" * 512
        return vod_m3u8

    with mock.patch.object(playback, "fetch_with_headers", side_effect=fake_fetch):
        pb = playback.verify_playback("https://cdn.example/index.m3u8", mode="fast")
    assert pb["success"] == 1
    assert pb["hls_has_endlist"] is True
    assert pb["hls_duration_s"] == 250.5

    db = tmp_path / "mm.db"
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

    with mock.patch.object(media_quality, "estimate_hls_duration", side_effect=AssertionError("must not refetch")):
        report = maccms_media.MacCMSMediaBridge(
            db,
            playback_check=lambda *_a, **_kw: {
                "success": 1,
                "m3u8_ok": 1,
                "latency_ms": 150,
                "first_frame_ms": 120,
                "hls_duration_s": 500.0,
            },
            ffprobe_runner=lambda *_a, **_kw: {
                "success": True,
                "streams": [{"codec_type": "video", "width": 1920, "height": 1080, "codec_name": "h264"}],
                "format": {},
            },
            safety_check=lambda _u: True,
        ).run(limit=10, workers=2, deadline_seconds=60.0)

    assert report["summary"]["media_passed"] == 2
    assert report["summary"]["media_failed"] == 0


def test_prune_old_history_cleans_denied_candidate_version(tmp_path):
    db = tmp_path / "cv.db"
    con = sqlite3.connect(str(db))
    con.execute("CREATE TABLE list_state(fingerprint TEXT PRIMARY KEY, state TEXT)")
    con.execute("CREATE TABLE candidate_version(id INTEGER PRIMARY KEY, upstream_id TEXT, fingerprint TEXT, discovered_at TEXT)")
    old_ts = (datetime.now(timezone.utc) - timedelta(days=30)).isoformat()
    con.executemany("INSERT INTO list_state VALUES(?,?)", [("fp_deny", "deny"), ("fp_ok", "candidate")])
    con.executemany(
        "INSERT INTO candidate_version(upstream_id,fingerprint,discovered_at) VALUES(?,?,?)",
        [("u1", "fp_deny", old_ts), ("u1", "fp_ok", old_ts)],
    )
    con.commit()

    deleted = prune_old_history(con, retention_days=14, vacuum=False)
    remaining = [r[0] for r in con.execute("SELECT fingerprint FROM candidate_version").fetchall()]
    con.close()

    assert deleted["candidate_version"] == 1
    assert remaining == ["fp_ok"]
