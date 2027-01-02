#!/usr/bin/env python3
"""Pure-HTTP type=3 spider probe (AppYsV2 / AppYs / AppGet / XBPQ).

Avoids running arbitrary Java JARs by probing only HTTP/JSON protocols with
strict SSRF checks, bounded response sizes, and least-recently-probed rotation.
Never mutates ``list_state``.
"""

from __future__ import annotations

import argparse
import ast
import json
import logging
import os
import re
import sqlite3
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable
from urllib.parse import quote, urljoin, urlsplit

from ponyo_source_manager.core import net
from ponyo_source_manager.core.common import DATA_DIR, REPORT_DIR
from ponyo_source_manager.core.db import connect as db_connect
from ponyo_source_manager.core.source_filters import canonical_api_key, is_adult_source, strip_github_proxy
from ponyo_source_manager.probes import media_quality, playback

ADAPTER_VERSION = "http-spider-v1"
logger = logging.getLogger(__name__)
SUPPORTED_APIS = ("csp_AppYsV2", "csp_AppYs", "csp_AppGet", "csp_XBPQ")
DEFAULT_KEYWORDS = ("庆余年", "流浪地球", "熊出没")
MAX_BYTES = 524_288
MEDIA_URL_RE = re.compile(r"https?://[^\s\"'<>]+\.(?:m3u8|mp4|flv)(?:\?[^\s\"'<>]*)?", re.I)


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _extract_app_vod_list(payload: Any) -> list[dict[str, Any]]:
    if isinstance(payload, dict):
        for key in ("list", "data", "items"):
            val = payload.get(key)
            if isinstance(val, list):
                return [item for item in val if isinstance(item, dict)]
            if isinstance(val, dict) and isinstance(val.get("list"), list):
                return [item for item in val["list"] if isinstance(item, dict)]
    return []


def _extract_app_play_urls(detail: dict[str, Any]) -> list[str]:
    urls: list[str] = []
    raw_play = str(detail.get("vod_play_url") or "")
    for route in raw_play.split("$$$"):
        for ep in route.split("#"):
            candidate = ep.rsplit("$", 1)[-1].strip()
            if candidate.startswith(("http://", "https://")):
                urls.append(candidate)
    if not urls and isinstance(detail.get("vod_url_with_player"), list):
        for item in detail["vod_url_with_player"]:
            if not isinstance(item, dict):
                continue
            for ep in str(item.get("url") or "").split("#"):
                candidate = ep.rsplit("$", 1)[-1].strip()
                if candidate.startswith(("http://", "https://")):
                    urls.append(candidate)
    return list(dict.fromkeys(urls))


def _clean_ext_url(raw: str) -> str:
    text = str(raw or "").strip()
    if "$$$" in text:
        text = text.split("$$$", 1)[0]
    text = strip_github_proxy(text)
    if "$$$" in text:
        text = text.split("$$$", 1)[0]
    return text.split("#", 1)[0].strip().rstrip("\"'")


def _parse_rule_dict(raw: str) -> dict[str, Any]:
    text = str(raw or "").strip()
    if not text.startswith("{"):
        raise ValueError("not a dict literal")
    try:
        parsed = json.loads(text)
        if isinstance(parsed, dict):
            return parsed
    except ValueError:
        pass
    parsed = ast.literal_eval(text)
    if isinstance(parsed, dict):
        return parsed
    raise ValueError("parsed value is not a dict")


def probe_app_ys(
    api_base: str,
    *,
    keywords: tuple[str, ...] = DEFAULT_KEYWORDS,
    fetch_text: Callable[..., str] = net.fetch_text,
    playback_check: Callable[..., dict[str, Any]] = playback.verify_playback,
    timeout: float = 10.0,
) -> dict[str, Any]:
    """Probe an AppYsV2 / AppYs / AppGet JSON endpoint."""
    t0 = time.monotonic()
    raw = str(api_base or "").strip()
    if raw.startswith("{"):
        try:
            cfg = _parse_rule_dict(raw)
            extracted = ""
            for key in ("site", "host", "url"):
                val = cfg.get(key)
                if isinstance(val, str) and val.strip():
                    extracted = val.strip()
                    break
            raw = extracted
        except Exception:
            raw = ""
    base = _clean_ext_url(raw)
    if not base.startswith(("http://", "https://")):
        return {"success": 0, "stage": "encrypted_ext", "error": "encrypted or non-http ext"}
    try:
        safe_base = net.check_public_url(base, timeout=timeout)
    except Exception as exc:
        return {"success": 0, "stage": "ssrf", "error": str(exc)[:200]}

    sep = "&" if "?" in safe_base else "?"
    hit: dict[str, Any] | None = None
    matched_kw = ""
    for kw in keywords:
        search_url = f"{safe_base}{sep}wd={quote(kw)}&pg=1"
        try:
            text = fetch_text(search_url, timeout=timeout, max_bytes=MAX_BYTES)
            payload = json.loads(text)
            items = _extract_app_vod_list(payload)
            if items:
                hit = items[0]
                matched_kw = kw
                break
        except Exception:
            continue

    if not hit:
        return {
            "success": 0,
            "stage": "search",
            "latency_ms": int((time.monotonic() - t0) * 1000),
            "error": "no search result",
        }

    vod_id = str(hit.get("vod_id") or hit.get("id") or "").strip()
    play_urls = _extract_app_play_urls(hit)
    if not play_urls and vod_id:
        detail_url = f"{safe_base}{sep}ac=detail&ids={quote(vod_id)}"
        try:
            text = fetch_text(detail_url, timeout=timeout, max_bytes=MAX_BYTES)
            items = _extract_app_vod_list(json.loads(text))
            if items:
                play_urls = _extract_app_play_urls(items[0])
        except Exception:
            pass

    if not play_urls:
        return {
            "success": 0,
            "stage": "detail",
            "keyword": matched_kw,
            "latency_ms": int((time.monotonic() - t0) * 1000),
            "error": "no playable URLs",
        }

    play_url = play_urls[0]
    try:
        pb = playback_check(play_url, mode="deep")
    except TypeError:
        pb = playback_check(play_url)
    return {
        "success": int(bool(pb.get("success"))),
        "stage": None if pb.get("success") else "playback",
        "keyword": matched_kw,
        "play_url": play_url,
        "playback": pb,
        "latency_ms": int((time.monotonic() - t0) * 1000),
        "error": pb.get("error"),
    }


def probe_xbpq(
    ext_raw: str,
    *,
    keywords: tuple[str, ...] = DEFAULT_KEYWORDS,
    fetch_text: Callable[..., str] = net.fetch_text,
    timeout: float = 10.0,
) -> dict[str, Any]:
    """Safely probe an XBPQ JSON config using pure HTTP (no eval/JS execution)."""
    t0 = time.monotonic()
    cfg: dict[str, Any] = {}
    raw = str(ext_raw or "").strip()
    if raw.startswith("{"):
        try:
            cfg = _parse_rule_dict(raw)
        except Exception as exc:
            return {"success": 0, "stage": "invalid_ext", "error": f"bad json: {exc}"}
    elif raw.startswith(("http://", "https://")):
        try:
            cleaned_cfg_url = _clean_ext_url(raw)
            safe_cfg_url = net.check_public_url(cleaned_cfg_url, timeout=timeout)
            fetched = fetch_text(safe_cfg_url, timeout=timeout, max_bytes=MAX_BYTES)
            cfg = _parse_rule_dict(fetched)
        except Exception as exc:
            return {"success": 0, "stage": "config_fetch", "error": str(exc)[:200]}
    else:
        return {"success": 0, "stage": "invalid_ext", "error": "unsupported xbpq ext"}

    home_url = str(
        cfg.get("主页url")
        or cfg.get("homeUrl")
        or cfg.get("首页推荐链接")
        or cfg.get("主页")
        or ""
    ).strip()
    if not home_url:
        cate_url = str(cfg.get("分类url") or cfg.get("class_url") or "").strip()
        if cate_url.startswith(("http://", "https://")):
            parts = urlsplit(cate_url)
            if parts.scheme and parts.netloc:
                home_url = f"{parts.scheme}://{parts.netloc}/"
    search_tpl = str(cfg.get("搜索url") or cfg.get("searchUrl") or "").strip()
    target_url = ""
    if search_tpl:
        filled = search_tpl.replace("{wd}", quote(keywords[0])).replace("{pg}", "1")
        target_url = urljoin(home_url, filled) if home_url and not filled.startswith("http") else filled
    elif home_url:
        target_url = home_url
    else:
        return {"success": 0, "stage": "invalid_ext", "error": "missing home/search url"}

    if not target_url.startswith(("http://", "https://")):
        return {"success": 0, "stage": "invalid_ext", "error": "non-http target url"}
    try:
        safe_url = net.check_public_url(target_url, timeout=timeout)
        body = fetch_text(safe_url, timeout=timeout, max_bytes=MAX_BYTES)
    except Exception as exc:
        return {
            "success": 0,
            "stage": "http_fetch",
            "latency_ms": int((time.monotonic() - t0) * 1000),
            "error": str(exc)[:200],
        }

    media_hits = MEDIA_URL_RE.findall(body or "")
    low_body = (body or "").lower()
    bad_markers = (
        "just a moment",
        "verify you are human",
        "attention required",
        "access denied",
        "403 forbidden",
        "404 not found",
        "人机验证",
    )
    is_blocked_page = any(m in low_body[:4000] for m in bad_markers)
    has_content = len(body or "") >= 200
    ok = int(has_content and not is_blocked_page and ("<html" in low_body or "list" in low_body or bool(media_hits)))
    return {
        "success": ok,
        "stage": None if ok else ("blocked_page" if is_blocked_page else "empty_response"),
        "target_url": target_url,
        "media_hint_count": len(media_hits),
        "body_bytes": len(body or ""),
        "latency_ms": int((time.monotonic() - t0) * 1000),
        "error": None if ok else "response lacks expected HTML/JSON content",
    }


def load_http_spider_candidates(db_path: str | Path, limit: int = 80) -> list[dict[str, Any]]:
    placeholders = ",".join("?" for _ in SUPPORTED_APIS)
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
            f"WHERE r.type = 3 AND r.api IN ({placeholders}) "
            "AND COALESCE(ls.state, 'candidate') <> 'deny' "
            "AND COALESCE(r.ext, '') <> '' "
            "AND COALESCE(r.ext, '') NOT LIKE './%' "
            "AND NOT (r.api = 'csp_AppGet' AND r.ext NOT LIKE 'http%' AND r.ext NOT LIKE '{%') "
            "GROUP BY n.fingerprint "
            "ORDER BY (last_at IS NOT NULL), COALESCE(last_at, ''), r.id "
            "LIMIT ?",
            (ADAPTER_VERSION, *SUPPORTED_APIS, max(1, int(limit) * 4)),
        ).fetchall()
    finally:
        con.close()

    selected: list[dict[str, Any]] = []
    seen_keys: set[str] = set(allow_keys)
    for raw_id, fp, name, api, ext, _last_at in rows:
        if is_adult_source(str(name or ""), str(api or "")):
            continue
        ck = canonical_api_key(_clean_ext_url(str(ext or "")) or str(api or ""))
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


def run_http_spider_probe(
    db_path: str | Path,
    *,
    limit: int = 80,
    report_path: str | Path | None = None,
    fetch_text: Callable[..., str] = net.fetch_text,
    playback_check: Callable[..., dict[str, Any]] = playback.verify_playback,
    now: str | None = None,
) -> dict[str, Any]:
    now = now or _now()
    run_id = f"http-spider-{uuid.uuid4().hex[:12]}"
    candidates = load_http_spider_candidates(db_path, limit=limit)
    results: list[dict[str, Any]] = []
    passed = 0
    rows_to_insert: list[tuple[Any, ...]] = []

    for item in candidates:
        if item["api"] == "csp_XBPQ":
            res = probe_xbpq(item["ext"], fetch_text=fetch_text)
            test_type = "search"
        else:
            res = probe_app_ys(
                item["ext"],
                fetch_text=fetch_text,
                playback_check=playback_check,
            )
            test_type = "playback"
        if res.get("success"):
            passed += 1
            pb = res.get("playback") or {}
            if pb.get("first_frame_ms") is not None:
                res["first_frame_ms"] = pb.get("first_frame_ms")
            if "ad_suspected" in pb:
                res["ad_suspected"] = bool(pb.get("ad_suspected"))
            if pb.get("success") and (pb.get("video_width") or pb.get("m3u8_width")):
                w = int(pb.get("video_width") or pb.get("m3u8_width") or 0)
                h = int(pb.get("video_height") or pb.get("m3u8_height") or 0)
                tier = media_quality.classify_quality(
                    h, 0, width=w, video_codec=str(pb.get("video_codec") or "")
                )
                res["quality_tier"] = tier
                try:
                    dur_s = pb.get("hls_duration_s")
                    ff_ok = 0 if dur_s is None else int(bool(pb.get("ffprobe_valid") or pb.get("video_width")))
                    target_media_url = str(pb.get("final_url") or pb.get("url") or res.get("play_url") or "")
                    if dur_s is None and target_media_url and ".m3u8" not in target_media_url.lower():
                        try:
                            probed_mp = media_quality.probe_media(target_media_url)
                            if probed_mp and probed_mp.get("duration_s") is not None:
                                dur_s = probed_mp.get("duration_s")
                                ff_ok = int(bool(probed_mp.get("ffprobe_success", 1)))
                        except Exception:
                            pass
                    dur_pass = 1 if (dur_s is not None and float(dur_s) >= 180.0) else 0
                    mp_error = "via_playback_http_spider" if dur_s is None else None
                    con_mq = db_connect(db_path)
                    try:
                        con_mq.execute(
                            "INSERT INTO media_probe "
                            "(fingerprint, play_url, content_title, content_type, width, height, "
                            "video_bitrate, quality_tier, duration_s, min_duration_s, duration_pass, "
                            "duration_reason, ffprobe_success, success, error, probed_at) "
                            "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            (
                                item["fingerprint"],
                                str(pb.get("final_url") or pb.get("url") or res.get("play_url") or ""),
                                str(res.get("keyword") or ""),
                                "movie",
                                w,
                                h,
                                int(pb.get("throughput_kbps") or 0),
                                tier,
                                dur_s,
                                180.0,
                                dur_pass,
                                "via_playback_http_spider",
                                ff_ok,
                                1,
                                mp_error,
                                now,
                            ),
                        )
                        con_mq.commit()
                    finally:
                        con_mq.close()
                except Exception as exc:
                    logger.warning("media_probe insert failed for %s: %s", item["fingerprint"][:12], exc)
        entry = {
            "fingerprint": item["fingerprint"],
            "name": item["name"],
            "api": item["api"],
            **res,
        }
        results.append(entry)
        ev_json = json.dumps(entry, ensure_ascii=False)
        rows_to_insert.append(
            (
                item["fingerprint"],
                test_type,
                res.get("keyword") or "",
                int(bool(res.get("success"))),
                1 if res.get("success") else 0,
                res.get("latency_ms"),
                res.get("error"),
                res.get("stage"),
                run_id,
                ADAPTER_VERSION,
                ev_json,
                now,
            )
        )
        if test_type == "playback" and res.get("success"):
            for chain_stage in ("search", "detail", "episode"):
                rows_to_insert.append(
                    (
                        item["fingerprint"],
                        chain_stage,
                        res.get("keyword") or "",
                        1,
                        1,
                        res.get("latency_ms"),
                        None,
                        None,
                        run_id,
                        ADAPTER_VERSION,
                        ev_json,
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
    }
    if report_path:
        path = Path(report_path)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(
            json.dumps(
                {"generated_at": now, "summary": summary, "results": results},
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
    p.add_argument("--limit", type=int, default=int(os.environ.get("PONYO_HTTP_SPIDER_BUDGET", "80")))
    p.add_argument("--report", default=str(REPORT_DIR / "http-spider-report.json"))
    args = p.parse_args()
    print(json.dumps(run_http_spider_probe(args.db, limit=args.limit, report_path=args.report), ensure_ascii=False))


if __name__ == "__main__":
    main()
