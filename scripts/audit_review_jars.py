#!/usr/bin/env python3
"""Static pre-audit helper for review_required JARs used by high-score sources.

Reuses the fail-closed scanner from ``sync_spider_jar.audit_spider_jar`` and writes
a review report without ever mutating ``dependency_asset_approval``.
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import sqlite3
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from ponyo_source_manager.core import net
from ponyo_source_manager.core.common import DATA_DIR, REPORT_DIR
from ponyo_source_manager.core.db import utc_cutoff_iso
from ponyo_source_manager.core.source_filters import strip_github_proxy
from ponyo_source_manager.probes.scan_security import _jar_fetch_candidates


def _candidate_urls(url: str) -> list[str]:
    canonical = strip_github_proxy(url)
    candidates = list(_jar_fetch_candidates(canonical))
    if url not in candidates:
        candidates.append(url)
    return list(dict.fromkeys(c for c in candidates if c))


def _load_audit_fn():
    script_path = Path(__file__).resolve().parent / "sync_spider_jar.py"
    spec = importlib.util.spec_from_file_location("sync_spider_jar", script_path)
    if not spec or not spec.loader:
        raise RuntimeError("cannot load sync_spider_jar.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.audit_spider_jar


def load_review_jar_candidates(
    db_path: str | Path,
    *,
    min_score: float = 50.0,
    limit: int = 15,
    days: int = 7,
) -> list[dict[str, Any]]:
    cutoff = utc_cutoff_iso(days=days)
    con = sqlite3.connect(str(db_path))
    try:
        rows = con.execute(
            "SELECT d.content_sha256, MAX(COALESCE(NULLIF(d.fetched_url,''), d.effective_url)), "
            "       COUNT(DISTINCT d.fingerprint) AS fps "
            "FROM dependency_asset_evidence d "
            "JOIN score_snapshot s ON s.fingerprint = d.fingerprint "
            "LEFT JOIN dependency_asset_approval a ON lower(a.content_sha256) = lower(d.content_sha256) "
            "WHERE d.asset_type = 'jar' "
            "  AND d.validation_status = 'review_required' "
            "  AND d.content_sha256 IS NOT NULL AND d.content_sha256 <> '' "
            "  AND s.total_score >= ? AND s.scored_at >= ? "
            "  AND a.content_sha256 IS NULL "
            "GROUP BY d.content_sha256 "
            "ORDER BY fps DESC "
            "LIMIT ?",
            (float(min_score), cutoff, max(1, int(limit))),
        ).fetchall()
    finally:
        con.close()

    return [
        {
            "sha256": str(sha).lower(),
            "url": str(url or ""),
            "affected_high_score_fps": int(fps or 0),
        }
        for sha, url, fps in rows
        if url and str(url).startswith(("http://", "https://"))
    ]


def run_preaudit(
    db_path: str | Path,
    *,
    min_score: float = 50.0,
    limit: int = 15,
    report_path: str | Path | None = None,
    fetch_bytes: Callable[..., bytes] = net.fetch_bytes,
    check_url: Callable[..., str] = net.check_public_url,
    audit_fn: Callable[[bytes], dict[str, Any]] | None = None,
) -> dict[str, Any]:
    now = datetime.now(timezone.utc).isoformat()
    scanner = audit_fn or _load_audit_fn()
    candidates = load_review_jar_candidates(db_path, min_score=min_score, limit=limit)
    results: list[dict[str, Any]] = []
    approved = 0
    rejected = 0
    fetch_errors = 0

    for item in candidates:
        url = item["url"]
        blob: bytes | None = None
        fetched_url: str | None = None
        last_exc: Exception | None = None
        for candidate in _candidate_urls(url):
            try:
                safe_url = check_url(candidate, timeout=15.0)
                blob = fetch_bytes(safe_url, timeout=20.0, max_bytes=25 * 1024 * 1024)
                fetched_url = safe_url
                break
            except Exception as exc:
                last_exc = exc
        if blob is None:
            fetch_errors += 1
            results.append(
                {
                    **item,
                    "decision": "fetch_error",
                    "error": str(last_exc)[:200] if last_exc else "unknown error",
                    "findings": [],
                }
            )
            continue

        audit = scanner(blob)
        decision = str(audit.get("decision") or ("approved" if audit.get("approved") else "rejected"))
        if decision == "approved":
            approved += 1
        else:
            rejected += 1
        results.append(
            {
                **item,
                "fetched_url": fetched_url,
                "actual_sha256": audit.get("content_sha256"),
                "actual_md5": audit.get("actual_md5"),
                "size_bytes": audit.get("size_bytes"),
                "decision": decision,
                "findings": audit.get("findings") or [],
            }
        )

    summary = {
        "candidates": len(candidates),
        "approved_candidates": approved,
        "rejected_candidates": rejected,
        "fetch_errors": fetch_errors,
    }
    report = {
        "generated_at": now,
        "min_score": min_score,
        "summary": summary,
        "results": results,
    }
    if report_path:
        path = Path(report_path)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return report


def main() -> None:
    p = argparse.ArgumentParser(description="批量静态预审高分源依赖的 review_required JAR")
    p.add_argument("--db", default=str(DATA_DIR / "sources.db"))
    p.add_argument("--min-score", type=float, default=50.0)
    p.add_argument("--limit", type=int, default=15)
    p.add_argument("--report", default=str(REPORT_DIR / "jar-preaudit-report.json"))
    args = p.parse_args()
    report = run_preaudit(
        args.db,
        min_score=args.min_score,
        limit=args.limit,
        report_path=args.report,
    )
    print(json.dumps(report["summary"], ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
