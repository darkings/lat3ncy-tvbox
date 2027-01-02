# -*- coding: utf-8 -*-
from __future__ import annotations

import asyncio
import hashlib
import importlib.util
import io
import json
import sqlite3
import sys
import zipfile
from datetime import datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace

import pytest

SM_ROOT = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = SM_ROOT / "scripts"


def _load_script(name: str):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS_DIR / f"{name}.py")
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


def _make_jar_bytes(extra_name: str = "classes.dex", body: bytes = b"dex\n035\x00dummy") -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr(extra_name, body)
    return buf.getvalue()


def test_children_req_lib_re_supports_esm_and_optional_ext():
    from ponyo_source_manager.api import children

    sample = (
        "const a = require('./_lib.a.js');\n"
        "const b = $.require('./_lib.b');\n"
        "import x from './_lib.c.js';\n"
        "import { y } from './_lib.d';\n"
        "const z = import('./_lib.e');\n"
    )
    found = children._REQ_LIB_RE.findall(sample)
    assert set(found) == {"_lib.a.js", "_lib.b", "_lib.c.js", "_lib.d", "_lib.e"}


def test_children_trusted_proxy_ip_exact_cidr():
    from ponyo_source_manager.api import children

    req_pub = SimpleNamespace(
        client=SimpleNamespace(host="172.100.1.5"),
        headers={"x-forwarded-for": "1.2.3.4"},
    )
    req_docker = SimpleNamespace(
        client=SimpleNamespace(host="172.18.0.2"),
        headers={"x-real-ip": "8.8.8.8"},
    )
    assert children._extract_client_ip(req_pub) == "172.100.1.5"
    assert children._extract_client_ip(req_docker) == "8.8.8.8"


def test_direct_parse_shield_protects_second_waiter():
    from ponyo_source_manager.api import direct_parse

    async def _run():
        started = asyncio.Event()
        release = asyncio.Event()
        calls = 0

        async def _fake_do(*_args):
            nonlocal calls
            calls += 1
            started.set()
            await release.wait()
            return {"parse": 0, "url": "https://example.com/ok.m3u8"}

        orig = direct_parse._do_direct_resolve
        direct_parse._do_direct_resolve = _fake_do
        direct_parse._DIRECT_RESOLVE_CACHE.clear()
        direct_parse._DIRECT_INFLIGHT.clear()
        try:
            t1 = asyncio.create_task(direct_parse.direct_resolve("庆余年", "第1集", 1))
            await started.wait()
            t2 = asyncio.create_task(direct_parse.direct_resolve("庆余年", "第1集", 1))
            await asyncio.sleep(0.01)
            t1.cancel()
            with pytest.raises(asyncio.CancelledError):
                await t1
            release.set()
            res = await t2
            assert res == {"parse": 0, "url": "https://example.com/ok.m3u8"}
            assert calls == 1
        finally:
            direct_parse._do_direct_resolve = orig
            direct_parse._DIRECT_RESOLVE_CACHE.clear()
            direct_parse._DIRECT_INFLIGHT.clear()

    asyncio.run(_run())


def test_generate_temp_subscription_drops_and_rescues_danger_jars(tmp_path: Path):
    gts = _load_script("generate_temp_subscription")
    con = sqlite3.connect(str(tmp_path / "t.db"))
    con.execute(
        "CREATE TABLE dependency_asset_approval ("
        "content_sha256 TEXT PRIMARY KEY, asset_type TEXT, upstream_repo TEXT, "
        "upstream_commit TEXT, status TEXT, review_reason TEXT, approved_by TEXT, "
        "approved_at TEXT, expires_at TEXT, revoked_at TEXT, created_at TEXT, "
        "updated_at TEXT, upstream_path TEXT, git_blob_sha TEXT, provenance_verified_at TEXT)"
    )

    safe_jar = _make_jar_bytes(body=b"dex\n035\x00safe")
    guard_jar = _make_jar_bytes(body=b"dex\n035\x00Lcom/github/catvod/spider/DexNative;")

    def _fetch(u: str) -> bytes:
        if "safe" in u:
            return safe_jar
        return guard_jar

    sites = [
        {"key": "s_safe", "api": "csp_Safe", "jar": "https://ext.example.com/safe.jar"},
        {"key": "s_guard_drop", "api": "csp_Evil", "jar": "https://ext.example.com/guard.jar"},
        {"key": "s_guard_rescue", "api": "csp_Rescued", "jar": "https://ext.example.com/guard.jar"},
        {"key": "s_pat_drop", "api": "csp_BadPat", "jar": "https://ext.example.com/pg.jar"},
    ]
    stats = gts._self_host_custom_jars(
        sites,
        tmp_path,
        con,
        fetch_fn=_fetch,
        danger_fn=lambda _b: (False, False, False),
        native_guard_fn=lambda b: b"DexNative" in b,
        spider_classes={"Rescued"},
    )
    keys = [s["key"] for s in sites]
    assert "s_safe" in keys
    assert "s_guard_rescue" in keys
    assert "s_guard_drop" not in keys
    assert "s_pat_drop" not in keys
    rescued_site = next(s for s in sites if s["key"] == "s_guard_rescue")
    assert "jar" not in rescued_site
    assert stats["dropped_danger"] >= 2
    assert stats["rescued_danger"] == 1

    # Self-hosted approval writes NULL for git_blob_sha / upstream_path
    row = con.execute("SELECT upstream_path, git_blob_sha, upstream_commit FROM dependency_asset_approval").fetchone()
    assert row is not None
    assert row[0] is None
    assert row[1] is None
    assert row[2] == "self-hosted"
    con.close()


def test_live_registry_excludes_null_last_ok_at(tmp_path: Path):
    from ponyo_source_manager.probes.live_registry import LiveRegistry

    reg = LiveRegistry(tmp_path / "live.db")
    con = sqlite3.connect(str(tmp_path / "live.db"))
    now_iso = datetime.now(timezone.utc).isoformat()
    con.execute(
        "INSERT INTO live_stream_routes(channel, url, source_key, status, consec_fail, last_ok_at, latency_ms, res_tier, res_label, official_cdn, updated_at) "
        "VALUES('CCTV1', 'https://bad.example/1.m3u8', 'k', 'grace', 1, NULL, 100, 1080, '1080p', 0, ?)",
        (now_iso,),
    )
    con.execute(
        "INSERT INTO live_stream_routes(channel, url, source_key, status, consec_fail, last_ok_at, latency_ms, res_tier, res_label, official_cdn, updated_at) "
        "VALUES('CCTV1', 'https://good.example/1.m3u8', 'k', 'verified', 0, ?, 120, 1080, '1080p', 1, ?)",
        (now_iso, now_iso),
    )
    con.commit()
    con.close()
    good = reg.get_cached_good_routes("CCTV1", grace_hours=36)
    assert [g["url"] for g in good] == ["https://good.example/1.m3u8"]


def test_aggregate_live_deterministic_cross_channel_fp_dedupe():
    agg = _load_script("aggregate_live")
    built = [
        {"channel": "CCTV1", "routes": [{"url": "https://a/1.m3u8", "fingerprint": "fp-same"}]},
        {"channel": "小地方台", "routes": [{"url": "https://b/2.m3u8", "fingerprint": "fp-same"}, {"url": "https://b/3.m3u8", "fingerprint": "fp-uniq"}]},
    ]
    cleaned = agg.deduplicate_cross_channel_fingerprints(built)
    assert len(cleaned) == 2
    assert cleaned[0]["channel"] == "CCTV1"
    assert [r["url"] for r in cleaned[0]["routes"]] == ["https://a/1.m3u8"]
    assert [r["url"] for r in cleaned[1]["routes"]] == ["https://b/3.m3u8"]


def test_jx_parse_youku_timeout_not_capped_at_25():
    jx = _load_script("jx_parse_server")
    assert jx.timeout_for("youku") == 28.0
    assert jx._is_private_or_local_url("http://127.0.0.1/secret") is True
    assert jx._check_public_url_cached("http://169.254.169.254/latest/meta-data/") is False


def test_probe_conn_day_rotation_covers_all_four_slots():
    url = "https://example.com/api/vod"
    h = int(hashlib.md5(url.encode("utf-8")).hexdigest(), 16)
    slots_seen = set()
    base = datetime(2027, 1, 1, tzinfo=timezone.utc)
    for d in range(4):
        day_ord = (base + timedelta(days=d)).date().toordinal()
        slots_seen.add((h + day_ord) % 4)
    assert slots_seen == {0, 1, 2, 3}


def test_promote_demote_uses_7_day_min_and_raw_first_seen(tmp_path: Path):
    from ponyo_source_manager.scoring import promote_demote

    assert promote_demote.MIN_OBSERVATION_DAYS == 7
    con = sqlite3.connect(str(tmp_path / "pd.db"))
    con.execute("CREATE TABLE raw_source (id INTEGER PRIMARY KEY, first_seen_at TEXT)")
    con.execute("CREATE TABLE norm_source (raw_id INTEGER, fingerprint TEXT)")
    con.execute("CREATE TABLE score_snapshot (fingerprint TEXT, scored_at TEXT)")
    now = datetime.now(timezone.utc)
    con.execute("INSERT INTO raw_source VALUES(1, ?)", ((now - timedelta(days=8)).isoformat(),))
    con.execute("INSERT INTO norm_source VALUES(1, 'fp1')")
    con.execute("INSERT INTO score_snapshot VALUES('fp1', ?)", ((now - timedelta(days=1)).isoformat(),))
    assert promote_demote.get_observation_days(con, "fp1") >= 7
    con.close()


def test_scorer_self_hosted_jar_and_via_playback_duration(tmp_path: Path):
    from ponyo_source_manager.scoring import scorer

    con = sqlite3.connect(str(tmp_path / "sc.db"))
    now = datetime.now(timezone.utc)
    con.execute("CREATE TABLE norm_source (raw_id INTEGER, fingerprint TEXT)")
    con.execute("CREATE TABLE raw_source (id INTEGER PRIMARY KEY, type INTEGER, api TEXT)")
    con.execute(
        "CREATE TABLE dependency_asset_evidence ("
        "fingerprint TEXT, asset_type TEXT, validation_status TEXT, content_sha256 TEXT, inherited_from_root INTEGER)"
    )
    con.execute(
        "CREATE TABLE dependency_asset_approval ("
        "content_sha256 TEXT, status TEXT, expires_at TEXT, upstream_repo TEXT, upstream_commit TEXT, "
        "upstream_path TEXT, git_blob_sha TEXT, provenance_verified_at TEXT, approved_by TEXT)"
    )
    con.execute(
        "CREATE TABLE media_probe ("
        "fingerprint TEXT, quality_tier TEXT, duration_pass INTEGER, success INTEGER, error TEXT, "
        "ffprobe_success INTEGER, duration_s REAL, probed_at TEXT)"
    )
    # 1. Self-hosted JAR approval with NULL git_blob_sha
    con.execute("INSERT INTO raw_source VALUES(1, 3, 'csp_Custom')")
    con.execute("INSERT INTO norm_source VALUES(1, 'fp_custom')")
    con.execute("INSERT INTO dependency_asset_evidence VALUES('fp_custom', 'jar', 'review_required', 'abc123', 0)")
    con.execute(
        "INSERT INTO dependency_asset_approval VALUES('abc123', 'approved', ?, 'https://x/y.jar', 'self-hosted', NULL, NULL, ?, 'generate_temp_subscription')",
        ((now + timedelta(days=30)).isoformat(), now.isoformat()),
    )
    gate = scorer.compute_dependency_gate(con, "fp_custom", now=now)
    assert gate["complete"] is True
    assert gate["jar_approved"] == 1

    # 2. type=4 exempts inherited_from_root JAR
    con.execute("INSERT INTO raw_source VALUES(2, 4, 'http://127.0.0.1:5757/api/demo')")
    con.execute("INSERT INTO norm_source VALUES(2, 'fp_t4')")
    con.execute("INSERT INTO dependency_asset_evidence VALUES('fp_t4', 'jar', 'unknown', 'def456', 1)")
    gate_t4 = scorer.compute_dependency_gate(con, "fp_t4", now=now)
    assert gate_t4["complete"] is True
    assert gate_t4["exempted_inherited_jar"] is True

    # 3. via_playback_* with real duration_s counts in duration gate; NULL does not
    con.execute(
        "INSERT INTO media_probe VALUES('fp_q', 'fhd', 1, 1, 'via_playback_ffprobe', 1, 600.0, ?)",
        (now.isoformat(),),
    )
    con.execute(
        "INSERT INTO media_probe VALUES('fp_q', 'hd', 0, 1, 'via_playback_m3u8_label', 0, NULL, ?)",
        (now.isoformat(),),
    )
    q = scorer.compute_quality(con, "fp_q", days=7)
    assert q["duration_total"] == 1
    assert q["duration_pass_rate"] == 1.0
    con.close()


def test_db_prune_security_finding_by_rule_id_and_orphans(tmp_path: Path):
    from ponyo_source_manager.core import db as db_mod

    db_path = tmp_path / "p.db"
    con = db_mod.connect(db_path)
    con.execute("CREATE TABLE norm_source (fingerprint TEXT)")
    con.execute("CREATE TABLE list_state (fingerprint TEXT, state TEXT)")
    con.execute(
        "CREATE TABLE security_finding (id INTEGER PRIMARY KEY AUTOINCREMENT, fingerprint TEXT, target_url TEXT, rule_id TEXT, scanned_at TEXT)"
    )
    old = (datetime.now(timezone.utc) - timedelta(days=30)).isoformat()
    recent = datetime.now(timezone.utc).isoformat()
    con.execute("INSERT INTO norm_source VALUES('fp_keep')")
    con.execute("INSERT INTO list_state VALUES('fp_keep', 'allow')")
    con.execute("INSERT INTO security_finding(fingerprint,target_url,rule_id,scanned_at) VALUES('fp_keep','u1','r1',?)", (old,))
    con.execute("INSERT INTO security_finding(fingerprint,target_url,rule_id,scanned_at) VALUES('fp_keep','u1','r2',?)", (old,))
    con.execute("INSERT INTO security_finding(fingerprint,target_url,rule_id,scanned_at) VALUES('fp_orphan','u2','r1',?)", (recent,))
    con.commit()
    deleted = db_mod.prune_old_history(con, retention_days=7)
    rows = con.execute("SELECT fingerprint, rule_id FROM security_finding ORDER BY rule_id").fetchall()
    con.close()
    assert deleted["security_finding"] == 1
    assert rows == [("fp_keep", "r1"), ("fp_keep", "r2")]


def test_daily_publish_scoring_marker_alert(tmp_path: Path, monkeypatch):
    dp = _load_script("daily_publish")
    alerts = []
    monkeypatch.setattr(dp, "SM_DIR", tmp_path)
    monkeypatch.setattr(dp, "send_webhook_alert", lambda title, msg, level="warn": alerts.append((title, level)))
    assert dp.check_scoring_marker_freshness() is False
    assert alerts and alerts[0][1] == "warn"
    marker = tmp_path / "data" / "scoring_success.marker"
    marker.parent.mkdir(parents=True, exist_ok=True)
    marker.write_text("ok", encoding="utf-8")
    alerts.clear()
    assert dp.check_scoring_marker_freshness() is True
    assert alerts == []
