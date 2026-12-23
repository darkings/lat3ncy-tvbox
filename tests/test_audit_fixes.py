#!/usr/bin/env python3
"""深度审查修复项的定向回归测试。"""

from __future__ import annotations

import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

from ponyo_source_manager.core import db as core_db
from ponyo_source_manager.core import initdb, net
from ponyo_source_manager.probes import coverage_scheduler, probe_conn, scan_security
from ponyo_source_manager.probes.live import parse_live_channel_routes
from ponyo_source_manager.scoring import promote_demote


class AuditFixesTest(unittest.TestCase):
    def test_net_blocks_file_and_mapped_ipv6_ssrf(self) -> None:
        self.assertTrue(net._is_local("::ffff:127.0.0.1"))
        self.assertTrue(net._is_local("100.64.0.1"))
        self.assertTrue(net._is_local("169.254.169.254"))
        with self.assertRaises(ValueError):
            net.check_public_url("file:///etc/passwd")
        with self.assertRaises(ValueError):
            net.check_public_url("ftp://example.com/a")
        with self.assertRaises(ValueError):
            net.check_public_url("http://127.0.0.1:5757/api/foo")

    def test_live_parse_keeps_multiple_routes(self) -> None:
        m3u = (
            "#EXTM3U\n"
            '#EXTINF:-1 tvg-name="CCTV1",CCTV1\n'
            "https://a.example.com/1.m3u8\n"
            '#EXTINF:-1 tvg-name="CCTV1",CCTV1\n'
            "https://b.example.com/2.m3u8\n"
        )
        routes = parse_live_channel_routes(m3u)
        self.assertEqual(
            routes["CCTV1"],
            ["https://a.example.com/1.m3u8", "https://b.example.com/2.m3u8"],
        )

    def test_coverage_scheduler_rotates_least_recently_probed(self) -> None:
        covered = {}
        last_probed = {
            "fp_old_dead": "2026-12-20T00:00:00+00:00",
            "fp_recent_dead": "2026-12-23T00:00:00+00:00",
            "fp_never": "",
        }
        plan = coverage_scheduler.plan_round(
            covered,
            ["fp_recent_dead", "fp_old_dead", "fp_never"],
            "morning",
            budget=2,
            last_probed=last_probed,
        )
        self.assertEqual(plan["selected"], ["fp_never", "fp_old_dead"])

    def test_probe_conn_writes_shared_url_for_all_fingerprints(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db_path = Path(td) / "test.db"
            initdb.init_db(str(db_path))
            con = core_db.connect(db_path)
            shared_url = "https://shared.example.com/api.json"
            for idx in (1, 2):
                con.execute(
                    "INSERT INTO raw_source(import_batch,origin,site_key,name,type,api,ext,raw_json) "
                    "VALUES('b','o',?,?,'1',?,'','{}')",
                    (f"k{idx}", f"n{idx}", shared_url),
                )
                raw_id = con.execute("SELECT last_insert_rowid()").fetchone()[0]
                con.execute(
                    "INSERT INTO norm_source(raw_id,fingerprint,api_host,required_urls,jar_md5,spider_class,category,capabilities) "
                    "VALUES(?,?,'shared.example.com',?,'','','影视','[]')",
                    (raw_id, f"fp_{idx}", json.dumps([shared_url])),
                )
            con.commit()
            con.close()

            def fake_probe(url, *, now=None):
                return {
                    "dns_ok": 1,
                    "tcp_ok": 1,
                    "tls_ok": 1,
                    "http_status": 200,
                    "latency_ms": 50,
                    "ok": 1,
                    "err": None,
                    "probed_at": now,
                }

            summary = probe_conn.run_probe(
                str(db_path),
                timeslot="morning",
                probe_fn=fake_probe,
                inter_host_delay=0.0,
            )
            self.assertEqual(summary["rows_written"], 2)
            con = core_db.connect(db_path, readonly=True)
            fps = {r[0] for r in con.execute("SELECT fingerprint FROM conn_probe").fetchall()}
            con.close()
            self.assertEqual(fps, {"fp_1", "fp_2"})

    def test_scan_security_url_backoff_counts_consecutive_fails(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db_path = Path(td) / "sec.db"
            initdb.init_db(str(db_path))
            con = core_db.connect(db_path)
            url = "https://cdn.example.com/bad.jar"
            scan_security._ensure_url_fetch_state_table(con)
            scan_security._record_url_fetch_result(
                con, url, "jar", status="failed", error="timeout", now=core_db.utc_now_iso()
            )
            self.assertEqual(scan_security._url_fail_count(con, url, "jar"), 1)
            scan_security._record_url_fetch_result(
                con, url, "jar", status="failed", error="timeout", now=core_db.utc_now_iso()
            )
            self.assertEqual(scan_security._url_fail_count(con, url, "jar"), 2)
            scan_security._record_url_fetch_result(
                con, url, "jar", status="fetched", error=None, now=core_db.utc_now_iso()
            )
            self.assertEqual(scan_security._url_fail_count(con, url, "jar"), 0)
            con.close()

    def test_promote_demote_security_demotion_goes_deny_unthrottled(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db_path = Path(td) / "pd.db"
            initdb.init_db(str(db_path))
            con = core_db.connect(db_path)
            now = core_db.utc_now_iso()
            con.execute(
                "INSERT INTO raw_source(import_batch,origin,site_key,name,type,api,ext,raw_json) "
                "VALUES('b','o','k1','n1','1','https://a.example.com','','{}')"
            )
            raw_id = con.execute("SELECT last_insert_rowid()").fetchone()[0]
            con.execute(
                "INSERT INTO norm_source(raw_id,fingerprint,api_host,required_urls,jar_md5,spider_class,category,capabilities) "
                "VALUES(?,'fp_sec','a.example.com','[]','','','影视','[]')",
                (raw_id,),
            )
            con.execute(
                "INSERT INTO list_state(fingerprint,state,reason,updated_at) VALUES('fp_sec','allow','seed',?)",
                (now,),
            )
            con.execute(
                "INSERT INTO security_finding(fingerprint,target_url,asset_type,rule_id,severity,evidence,scanned_at) "
                "VALUES('fp_sec','inline','json','kill-process','high','ev',?)",
                (now,),
            )
            # 填满当日配额，验证高危安全淘汰仍不受节流且直入 deny
            for i in range(promote_demote.MAX_DAILY_CHANGES):
                con.execute(
                    "INSERT INTO promotion_log(fingerprint,action,old_state,new_state,reason,acted_at) "
                    "VALUES(?,'promote','candidate','allow','fill',?)",
                    (f"other_{i}", now),
                )
            con.commit()
            con.close()

            promote_demote.run_promote_demote(str(db_path), now=now)
            con = core_db.connect(db_path, readonly=True)
            state = con.execute(
                "SELECT state FROM list_state WHERE fingerprint='fp_sec'"
            ).fetchone()[0]
            con.close()
            self.assertEqual(state, "deny")

    def test_scan_security_preserves_findings_on_skipped_cooldown_and_handles_prefetch_error(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            db_path = Path(td) / "sec2.db"
            report_path = Path(td) / "report.json"
            rules_path = Path(td) / "rules.json"
            allow_path = Path(td) / "allow.json"
            rules_path.write_text("[]", encoding="utf-8")
            allow_path.write_text("[]", encoding="utf-8")
            initdb.init_db(str(db_path))
            con = core_db.connect(db_path)
            now = core_db.utc_now_iso()
            url = "https://bad.example.com/rule.js"
            con.execute(
                "INSERT INTO raw_source(import_batch,origin,site_key,name,type,api,ext,raw_json) "
                "VALUES('b','o','k1','n1','3','csp_Test',?,'{}')",
                (url,),
            )
            raw_id = con.execute("SELECT last_insert_rowid()").fetchone()[0]
            con.execute(
                "INSERT INTO norm_source(raw_id,fingerprint,api_host,required_urls,jar_md5,spider_class,category,capabilities) "
                "VALUES(?,'fp_cool','bad.example.com',?,'','','影视','[]')",
                (raw_id, json.dumps([url])),
            )
            con.execute(
                "INSERT INTO security_finding(fingerprint,target_url,asset_type,rule_id,severity,evidence,scanned_at) "
                "VALUES('fp_cool',?,'js','kill-process','high','ev',?)",
                (url, now),
            )
            scan_security._ensure_url_fetch_state_table(con)
            scan_security._record_url_fetch_result(
                con, url, "js", status="fetched", error=None, now=now
            )
            con.commit()
            con.close()

            def boom_text(_u):
                raise RuntimeError("boom")

            scan_security.run_scan(
                str(db_path),
                str(rules_path),
                str(allow_path),
                str(report_path),
                fetch_text=boom_text,
                now=now,
            )
            con = core_db.connect(db_path, readonly=True)
            kept = con.execute(
                "SELECT COUNT(*) FROM security_finding WHERE fingerprint='fp_cool' AND rule_id='kill-process'"
            ).fetchone()[0]
            con.close()
            self.assertEqual(kept, 1)


if __name__ == "__main__":
    unittest.main()
