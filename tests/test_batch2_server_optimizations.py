#!/usr/bin/env python3
"""Unit tests for Batch 1 & 2 server source-manager optimizations."""

from __future__ import annotations

import importlib.util
import json
import sqlite3
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest import mock

from ponyo_source_manager import scheduler
from ponyo_source_manager.core.initdb import init_db
from ponyo_source_manager.probes import drpy_runner
from ponyo_source_manager.scoring import dedupe, promote_demote, scorer

SOURCE_MANAGER_DIR = Path(__file__).resolve().parents[1]
SCRIPTS_DIR = SOURCE_MANAGER_DIR / "scripts"
POLICY_PATH = SOURCE_MANAGER_DIR / "config" / "policy.json"


def _load_script(name: str):
    path = SCRIPTS_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(f"_script_{name}", path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    return mod


def test_compute_dependency_gate_exempts_inherited_jar_for_http_maccms_only(tmp_path):
    db = tmp_path / "dep.db"
    init_db(str(db))
    now = datetime.now(timezone.utc).isoformat()
    con = sqlite3.connect(str(db))

    # 1. Pure HTTP MacCMS (type=1) with ONLY inherited root JAR -> exempted
    con.execute(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(1,'b','o','k1','暴风采集',1,'https://bfzy.tv/api.php/provide/vod/','','{}')"
    )
    con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(1,'fp_mac_inh','[]')")
    con.execute(
        "INSERT INTO dependency_asset_evidence"
        "(fingerprint,config_origin,source_field,effective_url,asset_type,declared_md5,"
        "resolution_status,inherited_from_root,fetch_status,validation_status,first_seen_at,last_seen_at) "
        "VALUES('fp_mac_inh','o','config.spider','https://x/s.jar','jar','','absolute',1,'fetched','review_required',?,?)",
        (now, now),
    )

    # 2. Pure HTTP MacCMS (type=1) with site-level JAR (inherited=0) -> NOT exempted
    con.execute(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(2,'b','o','k2','自定义JAR采集',1,'https://b.tv/api.php/provide/vod/','','{}')"
    )
    con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(2,'fp_mac_own','[]')")
    con.execute(
        "INSERT INTO dependency_asset_evidence"
        "(fingerprint,config_origin,source_field,effective_url,asset_type,declared_md5,"
        "resolution_status,inherited_from_root,fetch_status,validation_status,first_seen_at,last_seen_at) "
        "VALUES('fp_mac_own','o','site.jar','https://x/s.jar','jar','','absolute',0,'fetched','review_required',?,?)",
        (now, now),
    )

    # 3. Spider (type=3) with inherited root JAR -> NOT exempted
    con.execute(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(3,'b','o','k3','蜘蛛源',3,'csp_Wogg','','{}')"
    )
    con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(3,'fp_spider','[]')")
    con.execute(
        "INSERT INTO dependency_asset_evidence"
        "(fingerprint,config_origin,source_field,effective_url,asset_type,declared_md5,"
        "resolution_status,inherited_from_root,fetch_status,validation_status,first_seen_at,last_seen_at) "
        "VALUES('fp_spider','o','config.spider','https://x/s.jar','jar','','absolute',1,'fetched','review_required',?,?)",
        (now, now),
    )
    con.commit()

    g1 = scorer.compute_dependency_gate(con, "fp_mac_inh")
    g2 = scorer.compute_dependency_gate(con, "fp_mac_own")
    g3 = scorer.compute_dependency_gate(con, "fp_spider")
    con.close()

    assert g1["complete"] is True and g1["exempted_inherited_jar"] is True
    assert g2["complete"] is False and g2["exempted_inherited_jar"] is True
    assert g3["complete"] is False and g3["exempted_inherited_jar"] is False


def test_run_scoring_skips_snapshot_writes_for_unprobed_zombies(tmp_path):
    db = tmp_path / "score.db"
    init_db(str(db))
    now = datetime.now(timezone.utc).isoformat()
    con = sqlite3.connect(str(db))
    for i, fp in enumerate(("fp_active", "fp_z1", "fp_z2"), 1):
        con.execute(
            "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
            "VALUES(?,?,?,?,?,?,?,?,?)",
            (i, "b", "o", f"k{i}", f"源{i}", 1, f"https://s{i}.example/vod", "", "{}"),
        )
        con.execute(
            "INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(?,?,?)",
            (i, fp, "[]"),
        )
    con.execute(
        "INSERT INTO conn_probe(fingerprint,target_url,timeslot,ok,probed_at) VALUES(?,?,?,?,?)",
        ("fp_active", "https://s1.example/vod", "noon", 1, now),
    )
    con.commit()
    con.close()

    summary = scorer.run_scoring(str(db), timeslot="noon", now=now)
    con = sqlite3.connect(str(db))
    snaps = [r[0] for r in con.execute("SELECT fingerprint FROM score_snapshot").fetchall()]
    con.close()

    assert summary["total_scored"] == 3
    assert summary["skipped_unprobed_snapshots"] == 2
    assert snaps == ["fp_active"]


def test_promote_demote_fast_path_evaluates_only_allow_and_hard_pass(tmp_path):
    db = tmp_path / "pd.db"
    init_db(str(db))
    now_dt = datetime.now(timezone.utc)
    now = now_dt.isoformat()
    old_ts = (now_dt - timedelta(days=8)).isoformat()
    con = sqlite3.connect(str(db))

    # Existing allow source (healthy)
    con.execute(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(1,'b','o','ka','现有正式源',1,'https://allow.example/vod','','{}')"
    )
    con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(1,'fp_allow','[]')")
    con.execute(
        "INSERT INTO list_state(fingerprint,state,reason,updated_at) VALUES('fp_allow','allow','seed',?)",
        (old_ts,),
    )
    con.execute(
        "INSERT INTO score_snapshot(fingerprint,timeslot,total_score,hard_pass,scored_at) VALUES('fp_allow','daily',80,1,?)",
        (now,),
    )

    # Qualified hard_pass=1 candidate
    con.execute(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(2,'b','o','kp','优质候选源',1,'https://pass.example/vod','','{}')"
    )
    con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(2,'fp_pass','[]')")
    con.execute(
        "INSERT INTO score_snapshot(fingerprint,timeslot,total_score,hard_pass,scored_at) VALUES('fp_pass','daily',95,1,?)",
        (old_ts,),
    )
    con.execute(
        "INSERT INTO score_snapshot(fingerprint,timeslot,total_score,hard_pass,scored_at) VALUES('fp_pass','daily',96,1,?)",
        (now,),
    )
    for slot in ("morning", "noon", "evening"):
        con.execute(
            "INSERT INTO conn_probe(fingerprint,target_url,timeslot,ok,probed_at) VALUES('fp_pass','https://pass.example/vod',?,1,?)",
            (slot, now),
        )

    # 10 hard_pass=0 zombies
    for i in range(10):
        rid = 10 + i
        fp = f"fp_fail_{i}"
        con.execute(
            "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
            "VALUES(?,?,?,?,?,?,?,?,?)",
            (rid, "b", "o", f"kf{i}", f"失败源{i}", 1, f"https://f{i}.example/vod", "", "{}"),
        )
        con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(?,?,'[]')", (rid, fp))
        con.execute(
            "INSERT INTO score_snapshot(fingerprint,timeslot,total_score,hard_pass,scored_at) VALUES(?,'daily',99,0,?)",
            (fp, old_ts),
        )
    con.commit()
    con.close()

    res = promote_demote.run_promote_demote(str(db), now=now)
    con = sqlite3.connect(str(db))
    state_pass = con.execute("SELECT state FROM list_state WHERE fingerprint='fp_pass'").fetchone()
    state_fail = con.execute("SELECT state FROM list_state WHERE fingerprint='fp_fail_0'").fetchone()
    con.close()

    assert res["evaluated"] == 12
    assert res["promoted"] == 1
    assert state_pass and state_pass[0] == "allow"
    assert state_fail is None


def test_dedupe_merges_maccms_canonical_api_duplicates_and_prefers_allow(tmp_path):
    db = tmp_path / "dedupe.db"
    init_db(str(db))
    now = datetime.now(timezone.utc).isoformat()
    con = sqlite3.connect(str(db))
    rows = [
        (1, "fp1", "暴风1", "http://bfzy.tv/api.php/provide/vod"),
        (2, "fp2", "暴风2", "https://bfzy.tv/api.php/provide/vod/"),
        (3, "fp3", "暴风3", "https://bfzy.tv/api.php/provide/vod/from/bfm3u8/"),
    ]
    for rid, fp, name, api in rows:
        con.execute(
            "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
            "VALUES(?,?,?,?,?,?,?,?,?)",
            (rid, "b", "o", f"k{rid}", name, 1, api, "", "{}"),
        )
        con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(?,?,'[]')", (rid, fp))
    con.execute(
        "INSERT INTO list_state(fingerprint,state,reason,updated_at) VALUES('fp2','allow','manual',?)",
        (now,),
    )
    con.commit()
    con.close()

    rep = tmp_path / "dedupe-report.json"
    res = dedupe.run_dedupe(str(db), str(POLICY_PATH), str(rep))
    con = sqlite3.connect(str(db))
    grp = con.execute(
        "SELECT fingerprint, member_count, primary_raw_id FROM dedup_group"
    ).fetchall()
    con.close()

    assert res == {"total": 3, "groups": 1, "duplicates": 2}
    assert grp == [("fp2", 3, 2)]


def test_aggregate_live_raw_ip_relay_requires_two_consecutive_probes():
    agg = _load_script("aggregate_live")
    relay_url = "http://223.78.65.165:9901/tsfile/live/0006_1.m3u8?key=txiptv"
    official_url = "http://bp-resource-dfl.bestv.cn/148/3/video.m3u8"
    hls_body = "#EXTM3U\n#EXT-X-TARGETDURATION:4\nseg1.ts\n"

    assert agg._is_raw_ip_or_relay_stream(relay_url) is True
    assert agg.is_official_cdn(relay_url) is False
    assert agg.is_official_cdn(official_url) is True
    assert agg._is_raw_ip_or_relay_stream(official_url) is False

    # 1. Flaky :9901 passes 1st probe, fails 2nd probe -> rejected
    with mock.patch.object(agg.playback, "verify_playback", return_value={"success": 1, "latency_ms": 200}), \
         mock.patch.object(agg, "_probe_stream_header", side_effect=[(True, ""), (False, "timeout")]), \
         mock.patch.object(agg.net, "fetch_text", return_value=hls_body), \
         mock.patch.object(agg, "_probe_segment_realtime_ok", return_value=(True, "")):
        assert agg.probe_route(relay_url, "#EXTINF:-1,CCTV5P", stability_sleep=0) is None

    # 2. Stable :9901 passes both consecutive probes -> accepted as non-official verified
    with mock.patch.object(agg.playback, "verify_playback", return_value={"success": 1, "latency_ms": 200}), \
         mock.patch.object(agg, "_probe_stream_header", side_effect=[(True, ""), (True, "")]) as hdr_mock, \
         mock.patch.object(agg.net, "fetch_text", return_value=hls_body), \
         mock.patch.object(agg, "_probe_segment_realtime_ok", return_value=(True, "")):
        r = agg.probe_route(relay_url, "#EXTINF:-1,CCTV5P", stability_sleep=0)
        assert r is not None and r["status"] == "verified" and r["official_cdn"] is False
        assert hdr_mock.call_count == 2

    # 3. Official CDN only requires single probe
    with mock.patch.object(agg.playback, "verify_playback", return_value={"success": 1, "latency_ms": 150}), \
         mock.patch.object(agg, "_probe_stream_header", return_value=(True, "")) as hdr_mock2, \
         mock.patch.object(agg.net, "fetch_text", return_value=hls_body), \
         mock.patch.object(agg, "_probe_segment_realtime_ok", return_value=(True, "")):
        r2 = agg.probe_route(official_url, "#EXTINF:-1,东方卫视", stability_sleep=0)
        assert r2 is not None and r2["status"] == "verified" and r2["official_cdn"] is True
        assert hdr_mock2.call_count == 1

    # 4. order_channels puts fast official domestic CDN before flaky relay
    ordered = agg.order_channels(
        [
            {"channel": "CCTV5P", "best_status": "verified", "best_official_cdn": False, "best_latency_ms": 1713},
            {"channel": "东方卫视", "best_status": "verified", "best_official_cdn": True, "best_latency_ms": 244},
            {"channel": "五星体育", "best_status": "candidate", "best_official_cdn": False, "best_latency_ms": 10},
        ]
    )
    assert [c["channel"] for c in ordered] == ["东方卫视", "CCTV5P", "五星体育"]

    # 5. build_channel prefers official CDN over slightly faster relay IP
    def fake_probe(url, *_args, **_kw):
        if "bestv.cn" in url:
            return {"url": url, "latency_ms": 240, "res_tier": 2000, "res_label": "720p", "status": "verified", "official_cdn": True, "fingerprint": ""}
        return {"url": url, "latency_ms": 120, "res_tier": 3000, "res_label": "1080p", "status": "verified", "official_cdn": False, "fingerprint": ""}

    with mock.patch.object(agg, "probe_route", side_effect=fake_probe):
        ch = agg.build_channel("东方卫视", [(relay_url, "s1", ""), (official_url, "s2", "")], max_keep=3, workers=2)
    assert ch is not None and ch["routes"][0]["url"] == official_url
    assert ch["best_official_cdn"] is True


def test_drpy_runner_exponential_backoff_and_fatal_short_circuit(tmp_path):
    db = tmp_path / "drpy.db"
    init_db(str(db))
    now_dt = datetime.now(timezone.utc)
    con = sqlite3.connect(str(db))

    # fp_3_recent: 3 consecutive fails, latest 48h ago (within 72h base) -> skipped
    for i in range(3):
        con.execute(
            "INSERT INTO drpy_test_result(fingerprint,run_id,test_type,success,tested_at) VALUES('fp_3_recent',?,'search',0,?)",
            (f"r{i}", (now_dt - timedelta(hours=48 + i)).isoformat()),
        )
    # fp_3_expired: 3 consecutive fails, latest 100h ago (> 72h base) -> NOT skipped
    for i in range(3):
        con.execute(
            "INSERT INTO drpy_test_result(fingerprint,run_id,test_type,success,tested_at) VALUES('fp_3_expired',?,'search',0,?)",
            (f"r{i}", (now_dt - timedelta(hours=100 + i)).isoformat()),
        )
    # fp_5_exp: 5 consecutive fails, latest 200h ago (<= 288h exp backoff) -> skipped
    for i in range(5):
        con.execute(
            "INSERT INTO drpy_test_result(fingerprint,run_id,test_type,success,tested_at) VALUES('fp_5_exp',?,'search',0,?)",
            (f"r{i}", (now_dt - timedelta(hours=200 + i)).isoformat()),
        )
    con.commit()
    con.close()

    with mock.patch.dict("os.environ", {}, clear=False) as env:
        env.pop("PONYO_DRPY_BACKOFF_FAILS", None)
        env.pop("PONYO_DRPY_BACKOFF_HOURS", None)
        skipped = drpy_runner._backoff_fingerprints(db)
    assert skipped == {"fp_3_recent", "fp_5_exp"}

    # Fatal search short-circuit: stops after keyword 1 on T4 HTTP 500
    db2 = tmp_path / "drpy_sc.db"
    init_db(str(db2))
    con = sqlite3.connect(str(db2))
    con.execute(
        "INSERT INTO raw_source(id,import_batch,origin,site_key,name,type,api,ext,raw_json) "
        "VALUES(1,'b','o','ks','T4站',4,'http://127.0.0.1:5757/api/demo','','{}')"
    )
    con.execute("INSERT INTO norm_source(raw_id,fingerprint,required_urls) VALUES(1,'fp_t4','[]')")
    con.commit()
    con.close()

    kw_path = tmp_path / "kw.json"
    kw_path.write_text(json.dumps(["词一", "词二", "词三"], ensure_ascii=False), encoding="utf-8")

    calls: list[str] = []

    def fake_runner(_rule, _action, params):
        calls.append(params.get("keyword", ""))
        return {"list": [], "error": "T4 HTTP 500"}

    drpy_runner.run_batch_test(str(db2), str(kw_path), runner=fake_runner)
    assert len(calls) == 1


def test_scheduler_run_quick_skips_scan_security_by_default_and_crontab_has_refresh_parsers():
    called: list[str] = []

    def fake_run(_args, name, *_a, **_kw):
        called.append(name)
        return {"returncode": 0, "output": "", "duration_ms": 0, "error": None}

    with mock.patch.dict("os.environ", {}, clear=False) as env:
        env.pop("PONYO_QUICK_SCAN_SECURITY", None)
        with mock.patch.object(scheduler, "_run_subprocess", side_effect=fake_run):
            scheduler.run_quick("dummy.db", run_discovery=False, timeslot="noon")
    assert called == ["probe_conn"]

    called.clear()
    with mock.patch.dict("os.environ", {"PONYO_QUICK_SCAN_SECURITY": "1"}, clear=False):
        with mock.patch.object(scheduler, "_run_subprocess", side_effect=fake_run):
            scheduler.run_quick("dummy.db", run_discovery=False, timeslot="noon")
    assert called == ["probe_conn", "scan_security"]

    cron = scheduler.generate_crontab("/opt/ponyo-source-manager/data/sources.db", python="/usr/bin/python3")
    assert "scripts/refresh_parsers.py" in cron
