#!/usr/bin/env python3
"""4K cloud-drive source lane probe (Quark / UC / Alipan / 189 / 115 / 139).

Checks share-link index endpoints and share-page HTTP liveness without downloading
video files through the probe server. Never mutates ``list_state``.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sqlite3
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from ponyo_source_manager.core import net
from ponyo_source_manager.core.common import DATA_DIR, REPORT_DIR
from ponyo_source_manager.core.source_filters import is_adult_source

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


def _strip_tvbox_params(url: str) -> str:
    cleaned = str(url or "").strip()
    if "$$$" in cleaned:
        cleaned = cleaned.split("$$$", 1)[0]
    cleaned = cleaned.split("#", 1)[0].strip().rstrip("\"'")
    return cleaned


def extract_cloud_share_urls(text: str) -> list[str]:
    return list(dict.fromkeys(_strip_tvbox_params(u) for u in CLOUD_SHARE_RE.findall(str(text or "")) if _strip_tvbox_params(u)))


def extract_site_base_url(ext_raw: str) -> str:
    raw = str(ext_raw or "").strip()
    if raw.startswith(("http://", "https://")):
        return _strip_tvbox_params(raw)
    if raw.startswith("{"):
        try:
            doc = json.loads(raw)
            if isinstance(doc, dict):
                for key in ("site", "url", "baseUrl", "host"):
                    val = str(doc.get(key) or "").strip()
                    if val.startswith(("http://", "https://")):
                        return _strip_tvbox_params(val)
        except ValueError:
            pass
    m = re.search(r"https?://[^\s\"'<>]+", raw)
    return _strip_tvbox_params(m.group(0)) if m else ""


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
    target = share_urls[0] if share_urls else extract_site_base_url(ext)
    if not target and api.startswith(("http://", "https://")):
        target = api
    if not target:
        return {
            "success": 0,
            "stage": "missing_endpoint",
            "latency_ms": 0,
            "share_urls_found": 0,
            "error": "no HTTP endpoint or cloud share URL in ext/api",
        }
    try:
        safe_url = net.check_public_url(target, timeout=timeout)
        body = fetch_text(safe_url, timeout=timeout, max_bytes=MAX_BYTES)
    except Exception as exc:
        return {
            "success": 0,
            "stage": "http_fetch",
            "target_url": target,
            "latency_ms": int((time.monotonic() - t0) * 1000),
            "share_urls_found": len(share_urls),
            "error": str(exc)[:200],
        }

    low = (body or "").lower()
    if any(marker in low for marker in DEAD_SHARE_MARKERS):
        return {
            "success": 0,
            "stage": "expired_share",
            "target_url": target,
            "latency_ms": int((time.monotonic() - t0) * 1000),
            "share_urls_found": len(share_urls),
            "error": "share link appears expired or deleted",
        }

    discovered_shares = extract_cloud_share_urls(body or "")
    total_shares = len(set(share_urls) | set(discovered_shares))
    ok = int(len(body or "") >= 100)
    return {
        "success": ok,
        "stage": None if ok else "empty_response",
        "target_url": target,
        "latency_ms": int((time.monotonic() - t0) * 1000),
        "share_urls_found": total_shares,
        "is_4k_labeled": bool(re.search(r"4k|2160|hdr|蓝光|原盘|杜比", str(source.get("name") or ""), re.I)),
        "error": None if ok else "response too short",
    }


def load_cloud_candidates(db_path: str | Path, limit: int = 30) -> list[dict[str, Any]]:
    placeholders = ",".join("?" for _ in CLOUD_APIS)
    con = sqlite3.connect(str(db_path))
    try:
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
            (ADAPTER_VERSION, *CLOUD_APIS, max(1, int(limit) * 2)),
        ).fetchall()
    finally:
        con.close()

    selected: list[dict[str, Any]] = []
    for raw_id, fp, name, api, ext, _last_at in rows:
        if is_adult_source(str(name or ""), str(api or "")):
            continue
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
    limit: int = 30,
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

    if rows_to_insert:
        con = sqlite3.connect(str(db_path))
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
    p.add_argument("--limit", type=int, default=int(os.environ.get("PONYO_CLOUD_BUDGET", "30")))
    p.add_argument("--report", default=str(REPORT_DIR / "cloud-4k-report.json"))
    args = p.parse_args()
    print(json.dumps(run_cloud_probe(args.db, limit=args.limit, report_path=args.report), ensure_ascii=False))


if __name__ == "__main__":
    main()
