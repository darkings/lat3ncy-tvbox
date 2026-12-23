#!/usr/bin/env python3
"""Tests for pipeline hardening: REPORT_DIR import, live bounds, DB prune+vacuum, alerts, and controlled JAR apply."""

from __future__ import annotations

import hashlib
import importlib.util
import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path

from ponyo_source_manager import scheduler
from ponyo_source_manager.core.db import prune_old_history
from ponyo_source_manager.probes import live as live_manager
from ponyo_source_manager.publishing import generate_subscription


def _load_preaudit():
    script_path = Path(__file__).resolve().parents[1] / "scripts" / "audit_review_jars.py"
    spec = importlib.util.spec_from_file_location("audit_review_jars", script_path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_generate_subscription_exports_report_dir():
    assert isinstance(generate_subscription.REPORT_DIR, Path)


def test_live_select_respects_max_candidates_and_deduplicates_urls(tmp_path, monkeypatch):
    db_path = tmp_path / "live.db"
    con = sqlite3.connect(db_path)
    con.execute("CREATE TABLE raw_source(id INTEGER PRIMARY KEY, site_key TEXT, name TEXT, api TEXT, ext TEXT)")
    con.execute("CREATE TABLE norm_source(fingerprint TEXT, raw_id INTEGER, category TEXT)")
    con.execute("CREATE TABLE list_state(fingerprint TEXT PRIMARY KEY, state TEXT)")
    rows = [
        (1, "k1", "直播1", "https://a.example/live.m3u", ""),
        (2, "k2", "直播2", "https://a.example/live.m3u", ""),  # duplicate URL
        (3, "k3", "直播3", "https://b.example/live.m3u", ""),
        (4, "k4", "直播4", "https://c.example/live.m3u", ""),
    ]
    con.executemany("INSERT INTO raw_source VALUES(?,?,?, ?,?)", rows)
    con.executemany(
        "INSERT INTO norm_source VALUES(?,?,'直播')",
        [("fp1", 1), ("fp2", 2), ("fp3", 3), ("fp4", 4)],
    )
    con.execute("INSERT INTO list_state VALUES('fp4', 'allow')")
    con.commit()
    con.close()

    monkeypatch.setattr(live_manager, "load_configured_live_candidates", lambda path=None: [])
    monkeypatch.setattr(live_manager, "load_test_channels", lambda path=None: ["CCTV1"])

    evaluated: list[str] = []

    def fake_eval(key, url, channels):
        evaluated.append(url)
        return {"key": key, "url": url, "hard_pass": False, "total_score": 10.0}

    summary = live_manager.select_official_live_source(
        str(db_path), max_candidates=2, deadline_seconds=60.0, evaluate_fn=fake_eval
    )
    assert evaluated == ["https://c.example/live.m3u", "https://a.example/live.m3u"]
    assert summary["evaluated_db_candidates"] == 2
    assert summary["deadline_reached"] is False
    assert summary["official_source"] is None


def test_prune_old_history_cleans_candidate_version_security_and_vacuums(tmp_path):
    db_path = tmp_path / "prune.db"
    con = sqlite3.connect(db_path)
    con.execute("CREATE TABLE score_snapshot(id INTEGER PRIMARY KEY, fingerprint TEXT, scored_at TEXT)")
    con.execute("CREATE TABLE candidate_version(id INTEGER PRIMARY KEY, upstream_id TEXT, fingerprint TEXT, discovered_at TEXT)")
    con.execute("CREATE TABLE security_finding(id INTEGER PRIMARY KEY, fingerprint TEXT, target_url TEXT, scanned_at TEXT)")
    con.execute("CREATE TABLE list_state(fingerprint TEXT PRIMARY KEY, state TEXT)")

    old_ts = (datetime.now(timezone.utc) - timedelta(days=45)).isoformat()
    new_ts = datetime.now(timezone.utc).isoformat()
    con.executemany(
        "INSERT INTO score_snapshot(fingerprint, scored_at) VALUES(?,?)",
        [("fp1", old_ts), ("fp1", old_ts), ("fp2", old_ts)],
    )
    con.executemany(
        "INSERT INTO candidate_version(upstream_id, fingerprint, discovered_at) VALUES(?,?,?)",
        [("u1", "fp1", old_ts), ("u1", "fp1", old_ts), ("u1", "fp2", new_ts)],
    )
    con.execute("INSERT INTO list_state VALUES('fp_deny', 'deny')")
    con.executemany(
        "INSERT INTO security_finding(fingerprint, target_url, scanned_at) VALUES(?,?,?)",
        [
            ("fp1", "https://a/1.jar", old_ts),
            ("fp1", "https://a/1.jar", new_ts),
            ("fp_deny", "https://b/2.jar", old_ts),
        ],
    )
    con.commit()

    deleted = prune_old_history(con, retention_days=14, vacuum=True)
    assert deleted["score_snapshot"] == 1
    assert deleted["candidate_version"] == 1
    assert deleted["security_finding"] == 2
    assert con.execute("SELECT COUNT(*) FROM score_snapshot").fetchone()[0] == 2
    assert con.execute("SELECT COUNT(*) FROM candidate_version").fetchone()[0] == 2
    assert con.execute("SELECT COUNT(*) FROM security_finding").fetchone()[0] == 1
    con.close()


def test_scheduler_collects_failed_stages_and_alerts():
    result = {
        "phase": "full",
        "results": {
            "discovery": {"discover": {"returncode": 0, "error": None}},
            "quick": {"probe_conn": {"returncode": -9, "error": "stage timeout after 7200s"}},
            "publish": {"phase": "publish", "results": {"release": {"returncode": 1, "error": "missing file"}}},
        },
    }
    captured: list[tuple[str, str, str]] = []
    failures = scheduler._alert_on_failures(
        "full",
        result,
        alert_fn=lambda title, body, level="warning": captured.append((title, body, level)) or True,
    )
    assert len(failures) == 2
    assert any("probe_conn" in f for f in failures)
    assert any("release" in f for f in failures)
    assert len(captured) == 1
    assert captured[0][2] == "error"


def test_apply_approved_jars_only_applies_verified_github_assets(tmp_path):
    mod = _load_preaudit()
    blob = b"clean-jar-bytes"
    sha = hashlib.sha256(blob).hexdigest()
    commit = "a" * 40
    report = {
        "results": [
            {
                "sha256": sha,
                "actual_sha256": sha,
                "decision": "approved",
                "findings": [],
                "url": "https://ghfast.top/https://raw.githubusercontent.com/org/repo/main/jar/a.jar",
                "fetched_url": "https://gh-proxy.com/https://raw.githubusercontent.com/org/repo/main/jar/a.jar",
                "affected_high_score_fps": 5,
            },
            {
                "sha256": "b" * 64,
                "actual_sha256": "b" * 64,
                "decision": "approved",
                "findings": [],
                "url": "https://raw.giteeusercontent.com/foo/bar/raw/master/b.jar",
                "affected_high_score_fps": 2,
            },
            {
                "sha256": "c" * 64,
                "actual_sha256": "d" * 64,
                "decision": "approved",
                "findings": [],
                "url": "https://raw.githubusercontent.com/org/repo/main/jar/c.jar",
                "affected_high_score_fps": 1,
            },
        ]
    }
    approved_calls: list[dict] = []

    def fake_approve(db_path, **kwargs):
        prov = kwargs["provenance_verifier"](kwargs["repo"], kwargs["commit"], kwargs["path"])
        approved_calls.append({"sha": kwargs["sha256"], "commit": kwargs["commit"], "prov": prov})
        return {"status": "approved"}

    res = mod.apply_approved_jars(
        tmp_path / "dummy.db",
        report,
        reviewer="tester",
        ls_remote_fn=lambda repo, ref: commit,
        check_url=lambda u, timeout=15.0: u,
        fetch_bytes=lambda u, timeout=30.0, max_bytes=1024: blob,
        fetch_text=lambda u, timeout=15.0, max_bytes=1024: "{}",
        approve_fn=fake_approve,
    )
    assert res["applied_count"] == 1
    assert res["skipped_count"] == 2
    assert approved_calls[0]["sha"] == sha
    assert approved_calls[0]["commit"] == commit
    assert approved_calls[0]["prov"]["content_sha256"] == sha


def test_generate_subscription_reuses_fresh_live_report_only_for_prod_db(tmp_path, monkeypatch):
    import json
    from ponyo_source_manager.core.initdb import init_db
    from ponyo_source_manager.publishing import children_aggregate

    data_dir = tmp_path / "data"
    report_dir = tmp_path / "reports"
    data_dir.mkdir()
    report_dir.mkdir()
    prod_db = data_dir / "sources.db"
    other_db = tmp_path / "other.db"
    init_db(prod_db)
    init_db(other_db)

    (report_dir / "children-report.json").write_text(
        json.dumps({"summary": {"tvbox_site": {"key": "children_agg", "name": "少儿", "type": 3, "api": "https://api.ponyo.fun/children"}}}),
        encoding="utf-8",
    )
    (report_dir / "live-report.json").write_text(
        json.dumps({"summary": {"official_key": "live1", "official_url": "https://live.example/all.m3u", "official_score": 90}}),
        encoding="utf-8",
    )

    monkeypatch.setattr(generate_subscription, "DATA_DIR", data_dir)
    monkeypatch.setattr(generate_subscription, "REPORT_DIR", report_dir)
    monkeypatch.setattr(
        generate_subscription,
        "_load_approved_jar_urls",
        lambda con, *, now, base_url=None: {},
    )

    live_calls: list[str] = []
    children_calls: list[str] = []

    def fake_select_live(db_path, *, now=None):
        live_calls.append(str(db_path))
        return {"official_key": None, "official_url": None, "official_score": 0}

    def fake_children(db_path, *, now=None):
        children_calls.append(str(db_path))
        return {"tvbox_site": None}

    monkeypatch.setattr(live_manager, "select_official_live_source", fake_select_live)
    monkeypatch.setattr(children_aggregate, "aggregate_children_sources", fake_children)

    out1 = tmp_path / "out_prod"
    generate_subscription.generate_all_subscriptions(prod_db, output_dir=out1)
    assert live_calls == []
    assert children_calls == []
    live_cfg = json.loads((out1 / "ponyo-live.json").read_text(encoding="utf-8"))
    assert live_cfg["lives"][0]["url"] == "https://live.example/all.m3u"

    out2 = tmp_path / "out_other"
    generate_subscription.generate_all_subscriptions(other_db, output_dir=out2)
    assert live_calls == [str(other_db)]
    assert children_calls == [str(other_db)]
