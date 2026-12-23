#!/usr/bin/env python3
"""Static pre-audit helper for review_required JARs used by high-score sources.

Reuses the fail-closed scanner from ``sync_spider_jar.audit_spider_jar`` and writes
a review report without ever mutating ``dependency_asset_approval``.
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import re
import sqlite3
import subprocess
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from ponyo_source_manager.core import net
from ponyo_source_manager.core.common import DATA_DIR, REPORT_DIR
from ponyo_source_manager.core.db import utc_cutoff_iso
from ponyo_source_manager.core.source_filters import strip_github_proxy
from ponyo_source_manager.probes import dependency_approval
from ponyo_source_manager.probes.scan_security import _jar_fetch_candidates

_GITHUB_RAW_RE = re.compile(
    r"^https://raw\.githubusercontent\.com/([^/]+/[^/]+)/([^/]+)/(.+)$"
)
_COMMIT_SHA_RE = re.compile(r"^[0-9a-fA-F]{40}$")


def _resolve_github_ref(url: str) -> tuple[str, str, str] | None:
    canonical = strip_github_proxy(str(url or "").strip())
    m = _GITHUB_RAW_RE.match(canonical)
    if not m:
        return None
    repo, ref, path = m.groups()
    return repo, ref, path


def _resolve_commit_sha(
    repo: str,
    ref: str,
    *,
    fetch_text: Callable[..., str] = net.fetch_text,
    ls_remote_fn: Callable[[str, str], str] | None = None,
) -> str:
    if _COMMIT_SHA_RE.fullmatch(ref):
        return ref.lower()
    api_url = f"https://api.github.com/repos/{repo}/commits/{ref}"
    try:
        payload = json.loads(fetch_text(api_url, timeout=15.0, max_bytes=2 * 1024 * 1024))
        sha = str(payload.get("sha") or "").strip().lower()
        if _COMMIT_SHA_RE.fullmatch(sha):
            return sha
    except Exception:
        pass
    if ls_remote_fn is not None:
        sha = str(ls_remote_fn(repo, ref) or "").strip().lower()
        if _COMMIT_SHA_RE.fullmatch(sha):
            return sha
        raise RuntimeError(f"cannot resolve commit sha for {repo}@{ref}")
    proc = subprocess.run(
        ["git", "ls-remote", f"https://github.com/{repo}.git", f"refs/heads/{ref}"],
        capture_output=True,
        text=True,
        timeout=15.0,
    )
    if proc.returncode == 0 and proc.stdout.strip():
        sha = proc.stdout.strip().splitlines()[0].split()[0].strip().lower()
        if _COMMIT_SHA_RE.fullmatch(sha):
            return sha
    raise RuntimeError(f"cannot resolve commit sha for {repo}@{ref}")


def _git_blob_sha(data: bytes) -> str:
    return hashlib.sha1(b"blob " + str(len(data)).encode("ascii") + b"\0" + data).hexdigest()


def apply_approved_jars(
    db_path: str | Path,
    report: dict[str, Any],
    *,
    reviewer: str = "ponyo-preaudit",
    days: int = 60,
    fetch_bytes: Callable[..., bytes] = net.fetch_bytes,
    check_url: Callable[..., str] = net.check_public_url,
    fetch_text: Callable[..., str] = net.fetch_text,
    ls_remote_fn: Callable[[str, str], str] | None = None,
    approve_fn: Callable[..., dict[str, Any]] = dependency_approval.approve_asset,
) -> dict[str, Any]:
    """Apply clean pre-audited GitHub JARs into immutable approval tables."""
    applied: list[dict[str, Any]] = []
    skipped: list[dict[str, Any]] = []
    for item in report.get("results") or []:
        sha = str(item.get("sha256") or "").lower()
        actual_sha = str(item.get("actual_sha256") or "").lower()
        decision = str(item.get("decision") or "")
        findings = item.get("findings") or []
        url = str(item.get("fetched_url") or item.get("url") or "")
        if decision != "approved" or findings or not sha or actual_sha != sha:
            skipped.append({"sha256": sha, "reason": "not_clean_approved"})
            continue
        gh_ref = _resolve_github_ref(url) or _resolve_github_ref(str(item.get("url") or ""))
        if not gh_ref:
            skipped.append({"sha256": sha, "reason": "non_github_origin", "url": url})
            continue
        repo, ref, path = gh_ref
        try:
            commit = _resolve_commit_sha(
                repo, ref, fetch_text=fetch_text, ls_remote_fn=ls_remote_fn
            )
        except Exception as exc:
            skipped.append({"sha256": sha, "reason": f"commit_resolve_failed: {str(exc)[:120]}"})
            continue

        def _verify_provenance(v_repo: str, v_commit: str, v_path: str) -> dict[str, Any]:
            raw_url = f"https://raw.githubusercontent.com/{v_repo}/{v_commit}/{v_path}"
            last_exc: Exception | None = None
            for cand in _jar_fetch_candidates(raw_url):
                try:
                    safe = check_url(cand, timeout=15.0)
                    blob = fetch_bytes(safe, timeout=30.0, max_bytes=25 * 1024 * 1024)
                    return {
                        "upstream_path": v_path,
                        "git_blob_sha": _git_blob_sha(blob),
                        "content_sha256": hashlib.sha256(blob).hexdigest(),
                        "size_bytes": len(blob),
                    }
                except Exception as exc:
                    last_exc = exc
            raise RuntimeError(f"provenance fetch failed: {last_exc}")

        reason = f"预审静态扫描通过且无发现（影响 {int(item.get('affected_high_score_fps') or 0)} 个高分指纹），已核验固定 commit"
        try:
            res = approve_fn(
                str(db_path),
                sha256=sha,
                repo=repo,
                commit=commit,
                reviewer=reviewer,
                reason=reason,
                path=path,
                days=days,
                provenance_verifier=_verify_provenance,
            )
            applied.append({"sha256": sha, "repo": repo, "commit": commit, "path": path, "result": res})
        except Exception as exc:
            skipped.append({"sha256": sha, "reason": f"approve_failed: {str(exc)[:160]}"})

    return {"applied_count": len(applied), "skipped_count": len(skipped), "applied": applied, "skipped": skipped}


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
    p.add_argument("--apply-approved", action="store_true")
    p.add_argument("--reviewer", default="ponyo-preaudit")
    p.add_argument("--days", type=int, default=60)
    args = p.parse_args()
    report = run_preaudit(
        args.db,
        min_score=args.min_score,
        limit=args.limit,
        report_path=args.report,
    )
    output: dict[str, Any] = dict(report["summary"])
    if args.apply_approved:
        apply_res = apply_approved_jars(
            args.db, report, reviewer=args.reviewer, days=args.days
        )
        output["applied_count"] = apply_res["applied_count"]
        output["skipped_count"] = apply_res["skipped_count"]
        output["applied"] = [
            {"sha256": x["sha256"], "repo": x["repo"], "commit": x["commit"], "path": x["path"]}
            for x in apply_res["applied"]
        ]
        output["skipped"] = apply_res["skipped"]
    print(json.dumps(output, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
