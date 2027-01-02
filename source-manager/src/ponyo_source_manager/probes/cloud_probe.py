#!/usr/bin/env python3
"""4K cloud-drive source lane probe (Quark / UC / Alipan / 189 / 115 / 139).

Checks share-link index endpoints and share-page HTTP liveness without downloading
video files through the probe server. Never mutates ``list_state``.
"""

from __future__ import annotations

import argparse
import ast
import json
import os
import re
import sqlite3
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable
from urllib.parse import urlsplit

from ponyo_source_manager.core import net
from ponyo_source_manager.core.common import DATA_DIR, REPORT_DIR
from ponyo_source_manager.core.db import connect as db_connect
from ponyo_source_manager.core.source_filters import canonical_api_key, is_adult_source, strip_github_proxy

ADAPTER_VERSION = "cloud-probe-v1"
CLOUD_APIS = (
    "csp_PanWebShare",
    "csp_Wogg",
    "csp_WoGGGuard",
    "csp_Wobg",
    "csp_FishCloud",
    "csp_FourKHDR",
    "csp_4KZhinan",
    "csp_SeedHub",
    "csp_Wo4k",
    "csp_Yidong4K",
)
CLOUD_SHARE_RE = re.compile(
    r"https?://(?:"
    r"pan\.quark\.cn/s/[A-Za-z0-9]+|"
    r"drive\.uc\.cn/s/[A-Za-z0-9]+|"
    r"(?:www\.)?(?:alipan|aliyundrive)\.com/s/[A-Za-z0-9]+|"
    r"cloud\.189\.cn/(?:web/share|t)/[A-Za-z0-9?&=_-]+|"
    r"115\.com/s/[A-Za-z0-9]+|"
    r"caiyun\.139\.com/[A-Za-z0-9/?&=._-]+"
    r")",
    re.I,
)
DEAD_SHARE_MARKERS = ("已失效", "已删除", "不存在", "share not found", "file deleted", "违规")
MAX_BYTES = 262_144


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


_NON_SITE_SUBSTRINGS = (
    "token.json",
    "tok.txt",
    "cloud-drive.txt",
    "token.txt",
    "cookie.txt",
    "127.0.0.1",
    "localhost",
)


def _strip_tvbox_params(url: str) -> str:
    cleaned = str(url or "").strip()
    if "$$$" in cleaned:
        cleaned = cleaned.split("$$$", 1)[0]
    cleaned = cleaned.split("#", 1)[0].strip().rstrip("\"'")
    return cleaned


def _parse_ext_dict(raw: str) -> dict[str, Any] | None:
    text = str(raw or "").strip()
    if not text.startswith("{"):
        return None
    try:
        doc = json.loads(text)
        if isinstance(doc, dict):
            return doc
    except ValueError:
        pass
    try:
        doc = ast.literal_eval(text)
        if isinstance(doc, dict):
            return doc
    except (ValueError, SyntaxError):
        pass
    return None


def _is_non_site_ext_url(url: str) -> bool:
    low = str(url or "").strip().lower()
    if not low.startswith(("http://", "https://")):
        return True
    if any(marker in low for marker in _NON_SITE_SUBSTRINGS):
        return True
    try:
        parts = urlsplit(low)
    except ValueError:
        return True
    host = (parts.hostname or "").lower()
    if host in ("raw.githubusercontent.com", "github.com", "gist.githubusercontent.com"):
        if parts.path.endswith((".json", ".txt", ".js", ".py")):
            return True
    if host.endswith("raw.kkgithub.com") and parts.path.endswith((".json", ".txt")):
        return True
    return False


def _clean_candidate_url(raw_url: str) -> str:
    cleaned = _strip_tvbox_params(raw_url)
    cleaned = strip_github_proxy(cleaned)
    return _strip_tvbox_params(cleaned)


def extract_cloud_share_urls(text: str) -> list[str]:
    return list(dict.fromkeys(_strip_tvbox_params(u) for u in CLOUD_SHARE_RE.findall(str(text or "")) if _strip_tvbox_params(u)))


def extract_site_candidate_urls(ext_raw: str) -> list[str]:
    raw = str(ext_raw or "").strip()
    candidates: list[str] = []
    doc = _parse_ext_dict(raw)
    if doc is not None:
        for key in ("site", "url", "baseUrl", "host"):
            val = doc.get(key)
            if isinstance(val, str):
                candidates.append(_clean_candidate_url(val))
            elif isinstance(val, list):
                for entry in val:
                    if isinstance(entry, str):
                        candidates.append(_clean_candidate_url(entry))
    elif raw.startswith(("http://", "https://")):
        candidates.append(_clean_candidate_url(raw))
    else:
        for match in re.findall(r"https?://[^\s\"'<>]+", raw):
            candidates.append(_clean_candidate_url(match))

    filtered: list[str] = []
    seen: set[str] = set()
    for url in candidates:
        if not url or url in seen or _is_non_site_ext_url(url):
            continue
        seen.add(url)
        filtered.append(url)
    return filtered


def extract_site_base_url(ext_raw: str) -> str:
    candidates = extract_site_candidate_urls(ext_raw)
    return candidates[0] if candidates else ""


def _has_only_non_site_ext(ext_raw: str) -> bool:
    raw = str(ext_raw or "").strip()
    if not raw:
        return False
    doc = _parse_ext_dict(raw)
    if doc is not None and not extract_site_candidate_urls(raw):
        return any(
            k.lower() in ("token", "cookie", "cloud-drive")
            for k in doc.keys()
            if isinstance(k, str)
        )
    if raw.startswith(("http://", "https://")) and _is_non_site_ext_url(_clean_candidate_url(raw)):
        return True
    return False


def probe_cloud_source(
    source: dict[str, Any],
    *,
    fetch_text: Callable[..., str] = net.fetch_text,
    timeout: float = 8.0,
) -> dict[str, Any]:
    """Validate a cloud-drive 4K source's index endpoint or embedded share links."""
    t0 = time.monotonic()
    ext = str(source.get("ext") or "")
    api = str(source.get("api") or "")
    share_urls = extract_cloud_share_urls(ext)
    targets = list(share_urls[:1]) if share_urls else extract_site_candidate_urls(ext)[:3]
    if not targets and api.startswith(("http://", "https://")):
        cleaned_api = _clean_candidate_url(api)
        if not _is_non_site_ext_url(cleaned_api):
            targets = [cleaned_api]
    if not targets:
        stage = "non_site_ext" if _has_only_non_site_ext(ext) else "missing_endpoint"
        return {
            "success": 0,
            "stage": stage,
            "latency_ms": 0,
            "share_urls_found": 0,
            "error": (
                "ext only points to token/config file"
                if stage == "non_site_ext"
                else "no HTTP endpoint or cloud share URL in ext/api"
            ),
        }

    last_err = ""
    last_target = targets[0]
    last_stage = "http_fetch"
    for target in targets:
        last_target = target
        try:
            safe_url = net.check_public_url(target, timeout=timeout)
            body = fetch_text(safe_url, timeout=timeout, max_bytes=MAX_BYTES)
        except Exception as exc:
            last_stage = "http_fetch"
            last_err = str(exc)[:200]
            continue

        low = (body or "").lower()
        if any(marker in low for marker in DEAD_SHARE_MARKERS):
            last_stage = "expired_share"
            last_err = "share link appears expired or deleted"
            continue

        discovered_shares = extract_cloud_share_urls(body or "")
        total_shares = len(set(share_urls) | set(discovered_shares))
        ok = int(len(body or "") >= 100)
        if ok:
            return {
                "success": 1,
                "stage": None,
                "target_url": target,
                "latency_ms": int((time.monotonic() - t0) * 1000),
                "share_urls_found": total_shares,
                "is_4k_labeled": bool(re.search(r"4k|2160|hdr|蓝光|原盘|杜比", str(source.get("name") or ""), re.I)),
                "error": None,
            }
        last_stage = "empty_response"
        last_err = "response too short"

    return {
        "success": 0,
        "stage": last_stage,
        "target_url": last_target,
        "latency_ms": int((time.monotonic() - t0) * 1000),
        "share_urls_found": len(share_urls),
        "error": last_err,
    }


def load_cloud_candidates(db_path: str | Path, limit: int = 60) -> list[dict[str, Any]]:
    placeholders = ",".join("?" for _ in CLOUD_APIS)
    con = db_connect(db_path)
    try:
        allow_keys: set[str] = set()
        for a_api, a_ext in con.execute(
            "SELECT r.api, COALESCE(r.ext, '') FROM norm_source n "
            "JOIN raw_source r ON r.id = n.raw_id "
            "JOIN list_state ls ON ls.fingerprint = n.fingerprint "
            "WHERE ls.state = 'allow'"
        ).fetchall():
            ck = canonical_api_key(str(a_ext or a_api or ""))
            if ck:
                allow_keys.add(ck)
        rows = con.execute(
            "SELECT r.id, n.fingerprint, r.name, r.api, COALESCE(r.ext, ''), "
            "  (SELECT MAX(t.tested_at) FROM drpy_test_result t "
            "   WHERE t.fingerprint = n.fingerprint AND t.adapter_version = ?) AS last_at "
            "FROM norm_source n "
            "JOIN raw_source r ON r.id = n.raw_id "
            "LEFT JOIN list_state ls ON ls.fingerprint = n.fingerprint "
            f"WHERE (r.api IN ({placeholders}) "
            "   OR r.api LIKE '%quanpan_csp.js%' "
            "   OR (r.type = 4 AND r.name LIKE '%[盘]%')) "
            "AND COALESCE(ls.state, 'candidate') <> 'deny' "
            "GROUP BY n.fingerprint "
            "ORDER BY (last_at IS NOT NULL), COALESCE(last_at, ''), r.id "
            "LIMIT ?",
            (ADAPTER_VERSION, *CLOUD_APIS, max(1, int(limit) * 4)),
        ).fetchall()
    finally:
        con.close()

    selected: list[dict[str, Any]] = []
    seen_keys: set[str] = set(allow_keys)
    for raw_id, fp, name, api, ext, _last_at in rows:
        if is_adult_source(str(name or ""), str(api or "")):
            continue
        ck = canonical_api_key(_clean_candidate_url(str(ext or "")) or str(api or ""))
        if ck and ck in seen_keys:
            continue
        if ck:
            seen_keys.add(ck)
        selected.append(
            {
                "raw_id": raw_id,
                "fingerprint": str(fp),
                "name": str(name or ""),
                "api": str(api or ""),
                "ext": str(ext or ""),
            }
        )
        if len(selected) >= limit:
            break
    return selected


def run_cloud_probe(
    db_path: str | Path,
    *,
    limit: int = 60,
    report_path: str | Path | None = None,
    fetch_text: Callable[..., str] = net.fetch_text,
    now: str | None = None,
) -> dict[str, Any]:
    now = now or _now()
    run_id = f"cloud-{uuid.uuid4().hex[:12]}"
    candidates = load_cloud_candidates(db_path, limit=limit)
    results: list[dict[str, Any]] = []
    verified_4k: list[dict[str, Any]] = []
    passed = 0
    rows_to_insert: list[tuple[Any, ...]] = []

    for item in candidates:
        res = probe_cloud_source(item, fetch_text=fetch_text)
        entry = {
            "fingerprint": item["fingerprint"],
            "name": item["name"],
            "api": item["api"],
            **res,
        }
        results.append(entry)
        if res.get("success"):
            passed += 1
            if res.get("is_4k_labeled") or res.get("share_urls_found", 0) > 0:
                verified_4k.append(entry)
        rows_to_insert.append(
            (
                item["fingerprint"],
                "cloud_liveness",
                "",
                int(bool(res.get("success"))),
                int(res.get("share_urls_found") or 0),
                res.get("latency_ms"),
                res.get("error"),
                res.get("stage"),
                run_id,
                ADAPTER_VERSION,
                json.dumps(entry, ensure_ascii=False),
                now,
            )
        )
        if res.get("success"):
            rows_to_insert.append(
                (
                    item["fingerprint"],
                    "search",
                    "",
                    1,
                    int(res.get("share_urls_found") or 1),
                    res.get("latency_ms"),
                    None,
                    None,
                    run_id,
                    ADAPTER_VERSION,
                    json.dumps(entry, ensure_ascii=False),
                    now,
                )
            )

    if rows_to_insert:
        con = db_connect(db_path)
        try:
            con.executemany(
                "INSERT INTO drpy_test_result "
                "(fingerprint,test_type,keyword,success,result_count,latency_ms,"
                "error,failure_stage,run_id,adapter_version,evidence_json,tested_at) "
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                rows_to_insert,
            )
            con.commit()
        finally:
            con.close()

    summary = {
        "run_id": run_id,
        "adapter_version": ADAPTER_VERSION,
        "probed": len(candidates),
        "passed": passed,
        "failed": len(candidates) - passed,
        "verified_4k_count": len(verified_4k),
    }
    if report_path:
        path = Path(report_path)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(
            json.dumps(
                {
                    "generated_at": now,
                    "summary": summary,
                    "verified_4k_sources": verified_4k,
                    "results": results,
                },
                ensure_ascii=False,
                indent=2,
            )
            + "\n",
            encoding="utf-8",
        )
    return summary


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--db", default=str(DATA_DIR / "sources.db"))
    p.add_argument("--limit", type=int, default=int(os.environ.get("PONYO_CLOUD_BUDGET", "60")))
    p.add_argument("--report", default=str(REPORT_DIR / "cloud-4k-report.json"))
    args = p.parse_args()
    print(json.dumps(run_cloud_probe(args.db, limit=args.limit, report_path=args.report), ensure_ascii=False))


if __name__ == "__main__":
    main()
