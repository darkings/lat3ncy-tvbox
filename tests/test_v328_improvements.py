"""Tests for v3.2.8 Source Manager improvements (#2–#7)."""
from __future__ import annotations

import asyncio
import hashlib
import importlib.util
import io
import sqlite3
import zipfile
from pathlib import Path

from fastapi.testclient import TestClient

from ponyo_source_manager.api import children, direct_parse
from ponyo_source_manager.core import db as sm_db
from ponyo_source_manager.probes import live
from ponyo_source_manager import scheduler

SCRIPTS_DIR = Path(__file__).resolve().parents[1] / "scripts"


def _load_script(name: str):
    path = SCRIPTS_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_db_drops_redundant_index_and_prunes_deny_snapshots(tmp_path: Path):
    con = sm_db.connect(tmp_path / "test.db")
    con.execute(
        "CREATE TABLE score_snapshot (id INTEGER PRIMARY KEY, fingerprint TEXT, scored_at TEXT, total_score REAL, hard_pass INTEGER)"
    )
    con.execute("CREATE TABLE list_state (fingerprint TEXT PRIMARY KEY, state TEXT)")
    con.execute("CREATE INDEX idx_score_snapshot_fp_id ON score_snapshot(fingerprint, id)")
    con.execute("INSERT INTO list_state VALUES ('bad_fp', 'deny'), ('ok_fp', 'allow')")
    old_ts = sm_db.utc_cutoff_iso(days=30)
    con.execute(
        "INSERT INTO score_snapshot VALUES (1, 'bad_fp', ?, 0, 0), (2, 'ok_fp', ?, 80, 1)",
        (old_ts, old_ts),
    )
    con.commit()

    sm_db.ensure_hot_indexes(con)
    idx_names = {
        r[0]
        for r in con.execute("SELECT name FROM sqlite_master WHERE type='index'").fetchall()
    }
    assert "idx_score_snapshot_fp_id" not in idx_names
    assert "idx_score_snapshot_at" in idx_names

    deleted = sm_db.prune_old_history(con, retention_days=14)
    assert deleted["score_snapshot"] == 1
    left = [r[0] for r in con.execute("SELECT fingerprint FROM score_snapshot").fetchall()]
    assert left == ["ok_fp"]
    con.close()


def test_scheduler_crontab_staggers_sunday_maintenance():
    cron = scheduler.generate_crontab("/opt/ponyo-source-manager/data/sources.db", "/opt/py")
    assert "0 5 * * 0 " in cron
    assert "30 3 * * 0 " not in cron
    assert "sync_tv_logos.py" in cron
    assert "# 7. 解析器测速刷新" in cron


def test_live_aliases_and_logo_aliases_for_missing_channels():
    assert live._normalize_channel_name("广东体育频道") == "广东体育"
    assert live._normalize_channel_name("CHC家庭影院高清") == "CHC家庭影院"
    assert live._normalize_channel_name("东方纪实") == "上海纪实人文"
    assert live._normalize_channel_name("重庆科教") == "重庆纪实"
    assert live._normalize_channel_name("凤凰香港频道") == "凤凰香港"

    sync_tv_logos = _load_script("sync_tv_logos")
    for ch in ("上海纪实人文", "凤凰香港", "重庆纪实"):
        assert ch in sync_tv_logos.ALIASES
        assert len(sync_tv_logos.ALIASES[ch]) >= 2


def test_direct_parse_negative_cache_and_singleflight(monkeypatch):
    direct_parse._DIRECT_RESOLVE_CACHE.clear()
    direct_parse._DIRECT_INFLIGHT.clear()
    calls = {"n": 0}

    async def _fake_search(client, api, kw):
        calls["n"] += 1
        await asyncio.sleep(0.05)
        return []

    monkeypatch.setattr(direct_parse, "load_dynamic_direct_sources", lambda: [{"name": "s1", "api": "https://a.test"}])
    monkeypatch.setattr(direct_parse, "search_source", _fake_search)

    async def _run():
        r1, r2 = await asyncio.gather(
            direct_parse.direct_resolve("不存在的测试片XYZ"),
            direct_parse.direct_resolve("不存在的测试片XYZ"),
        )
        assert r1 is None and r2 is None
        assert calls["n"] == 1
        # Negative cache hit should skip upstream search completely
        r3 = await direct_parse.direct_resolve("不存在的测试片XYZ")
        assert r3 is None
        assert calls["n"] == 1

    asyncio.run(_run())
    direct_parse._DIRECT_RESOLVE_CACHE.clear()
    direct_parse._DIRECT_INFLIGHT.clear()


def test_children_jx_rate_limiter_and_quality_endpoint(monkeypatch):
    children._JX_RATE_BUCKETS.clear()
    assert children._check_jx_rate_limit("1.2.3.4", now=100.0, limit=2) is True
    assert children._check_jx_rate_limit("1.2.3.4", now=101.0, limit=2) is True
    assert children._check_jx_rate_limit("1.2.3.4", now=102.0, limit=2) is False
    # After window slides past 60s, allowed again
    assert children._check_jx_rate_limit("1.2.3.4", now=162.0, limit=2) is True
    # testclient exempted
    assert children._check_jx_rate_limit("testclient", now=100.0, limit=1) is True

    monkeypatch.setattr(children, "query_quality", lambda db, s, t: {"tier": "fhd", "label": "1080P"})
    client = TestClient(children.app)
    r = client.get("/quality", params={"src": "s1", "title": "沙丘2"})
    assert r.status_code == 200
    assert r.json()["tier"] == "fhd"


def test_refresh_parsers_rejects_decoy_and_short_hls(monkeypatch):
    rp = _load_script("refresh_parsers")
    assert rp._is_real_media_url("https://cntv-203.m1907.top/abc/video.mp4") is False
    assert rp._is_real_media_url("ftp://example.com/a.m3u8") is False

    from ponyo_source_manager.probes import playback
    monkeypatch.setattr(playback, "inspect_hls_duration", lambda u, timeout=6.0: {"verdict": "short", "duration_s": 30})
    assert rp._is_real_media_url("https://cdn.example.com/preview.m3u8") is False

    monkeypatch.setattr(playback, "inspect_hls_duration", lambda u, timeout=6.0: {"verdict": "ok", "duration_s": 5400})
    assert rp._is_real_media_url("https://cdn.example.com/full.m3u8") is True


def test_self_host_custom_jars_rewrites_safe_and_skips_dangerous(tmp_path: Path):
    gts = _load_script("generate_temp_subscription")
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("classes.dex", b"dex\n035\x00" + b"\x00" * 128)
    fake_jar = buf.getvalue()
    sha256 = hashlib.sha256(fake_jar).hexdigest()
    md5 = hashlib.md5(fake_jar).hexdigest()

    con = sqlite3.connect(":memory:")
    con.execute(
        "CREATE TABLE dependency_asset_approval ("
        "content_sha256 TEXT PRIMARY KEY, asset_type TEXT, upstream_repo TEXT, upstream_commit TEXT, "
        "status TEXT, review_reason TEXT, approved_by TEXT, approved_at TEXT, expires_at TEXT, "
        "revoked_at TEXT, created_at TEXT, updated_at TEXT, upstream_path TEXT, git_blob_sha TEXT, "
        "provenance_verified_at TEXT)"
    )

    sites = [
        {"key": "ok", "jar": "https://third.example/safe.jpg;md5;1234"},
        {"key": "bad", "jar": "https://third.example/evil.jar"},
    ]

    def _fake_fetch(u: str) -> bytes:
        return b"\xff\xd8\xff\xe0jpg" + fake_jar if "safe" in u else fake_jar

    def _fake_danger(b: bytes):
        return (False, False, False)

    # First mark bad URL via danger_fn call counter
    seen_calls = []

    def _danger(b: bytes):
        seen_calls.append(1)
        return (True, True, False) if len(seen_calls) == 2 else (False, False, False)

    stats = gts._self_host_custom_jars(
        sites, tmp_path, con, fetch_fn=_fake_fetch, danger_fn=_danger
    )
    assert stats["rewritten"] == 1
    assert stats["skipped_danger"] == 1
    assert stats["dropped_danger"] == 1
    assert len(sites) == 1
    assert sites[0]["jar"] == f"https://api.ponyo.fun/assets/jar/{sha256}.jar;md5;{md5}"
    assert (tmp_path / "data" / "approved-assets" / "jar" / f"{sha256}.jar").read_bytes() == fake_jar
    row = con.execute(
        "SELECT status FROM dependency_asset_approval WHERE content_sha256=?", (sha256,)
    ).fetchone()
    assert row == ("approved",)
    con.close()
