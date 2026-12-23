#!/usr/bin/env python3
"""Tests for ad_suspected scoring penalty, compact scoring report, alerts, and live breaker."""

from __future__ import annotations

import importlib.util
import json
import sqlite3
from datetime import datetime, timezone
from pathlib import Path

from ponyo_source_manager.core import alerts
from ponyo_source_manager.scoring import scorer


def _load_script(name: str):
    script_path = Path(__file__).resolve().parents[1] / "scripts" / name
    spec = importlib.util.spec_from_file_location(script_path.stem, script_path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_ad_penalty_caps_at_15_and_applies_to_score(tmp_path):
    db_path = tmp_path / "test.db"
    con = sqlite3.connect(db_path)
    con.execute("CREATE TABLE raw_source(id INTEGER PRIMARY KEY, name TEXT, api TEXT)")
    con.execute("CREATE TABLE norm_source(raw_id INTEGER, fingerprint TEXT)")
    con.execute("CREATE TABLE list_state(fingerprint TEXT PRIMARY KEY, state TEXT)")
    con.execute(
        "CREATE TABLE conn_probe(fingerprint TEXT, timeslot TEXT, probed_at TEXT, ok INTEGER, target_url TEXT)"
    )
    con.execute(
        "CREATE TABLE media_probe(fingerprint TEXT, quality_tier TEXT, duration_pass INTEGER, success INTEGER, error TEXT, probed_at TEXT)"
    )
    con.execute(
        "CREATE TABLE drpy_test_result(id INTEGER PRIMARY KEY AUTOINCREMENT, fingerprint TEXT, test_type TEXT, keyword TEXT, success INTEGER, latency_ms INTEGER, tested_at TEXT, run_id TEXT, adapter_version TEXT, evidence_json TEXT)"
    )
    con.execute("INSERT INTO raw_source VALUES(1, 'HD源', 'https://hd.example.net/api')")
    con.execute("INSERT INTO norm_source VALUES(1, 'fp1')")
    now = datetime.now(timezone.utc).isoformat()
    for i in range(4):
        con.execute(
            "INSERT INTO drpy_test_result(fingerprint,test_type,keyword,success,latency_ms,tested_at,run_id,adapter_version,evidence_json) VALUES(?,?,?,?,?,?,?,?,?)",
            ("fp1", "playback", "k", 1, 800, now, f"r{i}", "maccms-media-v1", json.dumps({"ad_suspected": True})),
        )
    con.commit()
    pen = scorer.compute_ad_penalty(con, "fp1")
    assert pen["count"] == 4
    assert pen["penalty"] == 15.0

    result = scorer.score_fingerprint(con, "fp1")
    assert result["ad_suspected_count"] == 4
    assert result["metrics"]["ad_penalty"]["penalty"] == 15.0
    con.close()


def test_send_webhook_alert_silent_without_env(monkeypatch):
    monkeypatch.delenv("PONYO_ALERT_WEBHOOK_URL", raising=False)
    assert alerts.send_webhook_alert("t", "b") is False


def test_send_webhook_alert_posts_json(monkeypatch):
    captured: dict = {}

    class _Resp:
        status = 200

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    def fake_urlopen(req, timeout=8.0):
        captured["url"] = req.full_url
        captured["body"] = json.loads(req.data.decode("utf-8"))
        return _Resp()

    monkeypatch.setattr(alerts.urllib.request, "urlopen", fake_urlopen)
    ok = alerts.send_webhook_alert("title", "detail", level="error", webhook_url="https://hook.example.net/abc")
    assert ok is True
    assert captured["url"] == "https://hook.example.net/abc"
    assert captured["body"]["level"] == "error"
    assert "detail" in captured["body"]["text"]


def test_aggregate_live_host_fail_tracker_and_latency_filter(monkeypatch):
    agg = _load_script("aggregate_live.py")
    tracker = agg.HostFailTracker(threshold=2)
    tracker.record("https://bad.example.net/1.m3u8", False)
    assert tracker.should_skip("https://bad.example.net/2.m3u8") is False
    tracker.record("https://bad.example.net/2.m3u8", False)
    assert tracker.should_skip("https://bad.example.net/3.m3u8") is True
    tracker.record("https://good.example.net/1.m3u8", True)
    assert tracker.should_skip("https://good.example.net/2.m3u8") is False

    monkeypatch.setattr(
        agg.playback,
        "verify_playback",
        lambda url: {"success": 1, "latency_ms": 12000},
    )
    assert agg.probe_route("https://slow.example.net/live.m3u8", "", max_latency_ms=5000) is None
