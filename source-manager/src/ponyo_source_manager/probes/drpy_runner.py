#!/usr/bin/env python3
"""drpy2 业务功能测试：通过 subprocess 调用 drpy2 执行搜索/详情/选集/播放解析。

设计决策：
- drpy2 通过 Node.js 子进程调用，接口为 JSON stdin/stdout
- 所有 I/O 可注入，便于 mock 测试
- 测试结果写入 drpy_test_result 表
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sqlite3
import subprocess
import time
import uuid
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit

from ponyo_source_manager.core.common import (
    CONFIG_DIR,
    DATA_DIR,
    PONYO_HOME,
    REPORT_DIR,
)
from ponyo_source_manager.core.db import connect as db_connect, utc_cutoff_iso
from ponyo_source_manager.core.source_filters import strip_github_proxy
from ponyo_source_manager.discovery.audit_types import audit_source
from ponyo_source_manager.discovery.path_resolver import resolve_source_assets


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


PLATFORM_PAGE_HOSTS = {
    "iqiyi.com",
    "www.iqiyi.com",
    "v.qq.com",
    "youku.com",
    "www.youku.com",
    "mgtv.com",
    "www.mgtv.com",
    "bilibili.com",
    "www.bilibili.com",
}

DRPY_EXECUTION_ROUTE = "drpy_vod"
DRPY2_REVIEWED_ROUTE = "drpy2_reviewed"


def load_drpy2_rule_map(path: str | Path | None = None) -> dict[str, dict]:
    """Load reviewed drpy2 rule registry keyed by canonical proxy-stripped URL."""
    target = path if path is not None else os.environ.get("DRPY2_RULE_MAP_FILE", "").strip()
    if not target:
        return {}
    file_path = Path(target)
    if not file_path.is_file():
        return {}
    try:
        raw = json.loads(file_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    if not isinstance(raw, dict):
        return {}
    rules = raw.get("rules") if isinstance(raw.get("rules"), dict) else raw
    normalized: dict[str, dict] = {}
    for url, entry in rules.items():
        if not isinstance(url, str):
            continue
        canon = strip_github_proxy(url.strip())
        if canon:
            normalized[canon] = entry if isinstance(entry, dict) else {"module": str(entry)}
    return normalized


def _resolve_drpy2_rule_url(source: dict) -> str:
    ext = str(source.get("ext") or "").strip()
    if ext.startswith(("http://", "https://")):
        return strip_github_proxy(ext)
    try:
        resolved = resolve_source_assets(
            str(source.get("origin") or ""),
            source.get("api"),
            source.get("ext"),
            None,
        )
        eff_ext = str((resolved or {}).get("effective_ext") or "").strip()
        if eff_ext.startswith(("http://", "https://")):
            return strip_github_proxy(eff_ext)
        for rec in (resolved or {}).get("records") or []:
            if rec.get("source_field") == "ext":
                val = str(rec.get("effective_url") or "").strip()
                if val.startswith(("http://", "https://")):
                    return strip_github_proxy(val)
    except Exception:
        pass
    return ""


_FATAL_SEARCH_SIGNATURES = frozenset(
    {
        "t4_http_500",
        "timeout",
        "drpy_endpoint_required",
        "invalid_url",
        "placeholder_response",
    }
)


def _backoff_fingerprints(
    db_path: str | Path,
    *,
    min_fails: int | None = None,
    hours: int | None = None,
) -> set[str]:
    """Identify fingerprints with repeated consecutive failed drpy runs (exponential backoff)."""
    if min_fails is None:
        try:
            min_fails = int(os.environ.get("PONYO_DRPY_BACKOFF_FAILS", "3"))
        except ValueError:
            min_fails = 3
    if hours is None:
        try:
            hours = int(os.environ.get("PONYO_DRPY_BACKOFF_HOURS", "72"))
        except ValueError:
            hours = 72
    if min_fails <= 0 or hours <= 0:
        return set()
    try:
        con = db_connect(db_path)
        try:
            cols = {r[1] for r in con.execute("PRAGMA table_info(drpy_test_result)").fetchall()}
            if "test_type" in cols:
                rows = con.execute(
                    "SELECT fingerprint, run_id, "
                    "CASE "
                    "  WHEN MAX(CASE WHEN test_type='playback' AND success=1 THEN 1 ELSE 0 END) = 1 "
                    "       AND COALESCE(MIN(CASE WHEN test_type='ffprobe' THEN success ELSE NULL END), 1) = 1 "
                    "  THEN 1 "
                    "  WHEN MIN(success) = 1 THEN 1 "
                    "  ELSE 0 "
                    "END AS run_ok, "
                    "MAX(tested_at) "
                    "FROM drpy_test_result "
                    "WHERE run_id IS NOT NULL AND run_id <> '' "
                    "GROUP BY fingerprint, run_id "
                    "ORDER BY fingerprint, MAX(tested_at) DESC"
                ).fetchall()
            else:
                rows = con.execute(
                    "SELECT fingerprint, run_id, MAX(success), MAX(tested_at) "
                    "FROM drpy_test_result "
                    "WHERE run_id IS NOT NULL AND run_id <> '' "
                    "GROUP BY fingerprint, run_id "
                    "ORDER BY fingerprint, MAX(tested_at) DESC"
                ).fetchall()
        finally:
            con.close()
    except sqlite3.OperationalError:
        return set()

    by_fp: dict[str, list[tuple[int, str]]] = {}
    for fp, _run_id, ok, latest_at in rows:
        by_fp.setdefault(str(fp), []).append((int(bool(ok)), str(latest_at or "")))

    skipped: set[str] = set()
    for fp, history in by_fp.items():
        if len(history) < min_fails:
            continue
        latest_ok, latest_at = history[0]
        if latest_ok:
            continue
        streak = 0
        for ok, _at in history:
            if ok:
                break
            streak += 1
        if streak >= min_fails:
            effective_hours = min(336, hours * (2 ** min(4, streak - min_fails)))
            cutoff = utc_cutoff_iso(hours=effective_hours)
            if latest_at >= cutoff:
                skipped.add(fp)
    return skipped

DEFAULT_KEYWORD_PROFILES = {
    # 方向B(2026-08-27): 每泳道词池扩充, 测试时随机抽3个, 多天铺开清晰度样本
    "general": ["庆余年", "长相思", "流浪地球", "狂飙", "甄嬛传", "三体", "繁花", "漫长的季节"],
    "children": ["熊出没", "小猪佩奇", "汪汪队立大功", "超级飞侠", "喜羊羊", "奥特曼"],
    "animation": ["名侦探柯南", "斗罗大陆", "海贼王", "火影忍者", "鬼灭之刃", "咒术回战"],
    # 实测短剧源对具体剧名几乎全空，通用题材词（逆袭/重生/闪婚）稳定有结果
    "short_drama": ["逆袭", "重生", "闪婚", "总裁", "赘婿", "穿越"],
    "books_audio": ["斗破苍穹", "凡人修仙传", "诡秘之主", "雪中悍刀行", "全职法师", "遮天"],
    # 部分听书源对「周杰伦」常空，歌名词覆盖更稳
    "audio_music": ["海阔天空", "后来", "夜曲", "青花瓷", "平凡之路", "晴天"],
    "documentary": ["蓝色星球", "航拍中国", "地球脉动", "舌尖上的中国", "人生七年"],
}


def classify_content_lane(source: dict, audited: dict | None = None) -> str:
    """Assign a search profile without changing source quota or pass gates."""
    audited = audited or audit_source(source)
    roles = set(audited.get("content_roles") or [])
    text = " ".join(str(source.get(key) or "") for key in ("name", "site_key")).lower()

    if "children" in roles:
        return "children"
    if any(marker in text for marker in ("短剧", "短視頻", "短视频", "微短")):
        return "short_drama"
    if any(
        marker in text
        for marker in ("小说", "聽書", "听书", "有声", "有聲", "[书]", "┃书")
    ):
        return "books_audio"
    if any(
        marker in text for marker in ("动漫", "動漫", "动画", "動畫", "番剧", "二次元")
    ):
        return "animation"
    if any(marker in text for marker in ("纪录", "紀錄", "documentary")):
        return "documentary"
    if any(
        marker in text for marker in ("[听]", "┃听", "音乐", "音樂", "ktv", "mv", "dj")
    ):
        return "audio_music"
    return "general"


def load_keyword_profiles(path: str | Path) -> dict[str, list[str]]:
    """Load three distinct mandatory keywords per content lane."""
    document = json.loads(Path(path).read_text(encoding="utf-8"))
    if isinstance(document, list):
        configured = {"general": document}
    elif isinstance(document, dict) and isinstance(document.get("profiles"), dict):
        configured = document["profiles"]
    else:
        raise ValueError("test keyword config must be a list or contain profiles")

    profiles = {}
    for lane, defaults in DEFAULT_KEYWORD_PROFILES.items():
        values = configured.get(lane, defaults)
        if not isinstance(values, list):
            raise ValueError(f"keyword profile {lane} must be a list")
        keywords = [str(value).strip() for value in values if str(value).strip()]
        # 方向B(2026-08-27): 放开「只取前3」限制, 允许每泳道配置 >3 个关键词作为词池。
        # 每源测试时由 run_batch_test 从词池随机抽 3 个跑, 不同轮次命中不同节目,
        # 多天累积铺开清晰度样本覆盖, 避免永远只测固定那几个节目。
        if len(keywords) < 3 or len(set(keywords)) != len(keywords):
            raise ValueError(
                f"keyword profile {lane} needs at least 3 distinct keywords "
                f"(got {len(keywords)}, unique {len(set(keywords))})"
            )
        profiles[lane] = keywords  # 保留完整词池, 不再截断为前3
    return profiles


def classify_drpy_route(
    source: dict, *, reviewed_drpy2_rules: dict[str, dict] | None = None
) -> dict:
    """Route one source to its owning probe without treating skips as passes."""
    audited = audit_source(source)
    tags = set(audited.get("runtime_tags") or [])
    roles = set(audited.get("content_roles") or [])
    reviewed_url = ""

    if source.get("type") == 4 and "drpys" not in tags:
        route = "invalid_drpy_endpoint"
    elif "drpys" in tags:
        if roles & {"settings", "tool", "local"}:
            route = "excluded_tool"
        elif "live" in roles:
            route = "live_manager"
        elif "cloud_drive" in roles:
            route = "cloud_adapter"
        elif audited.get("testability") == "testable_now":
            route = DRPY_EXECUTION_ROUTE
        else:
            route = "invalid_drpy_endpoint"
    elif "drpy2" in tags:
        if reviewed_drpy2_rules:
            candidate_url = _resolve_drpy2_rule_url(source)
            if candidate_url and candidate_url in reviewed_drpy2_rules:
                route = DRPY2_REVIEWED_ROUTE
                reviewed_url = candidate_url
            else:
                route = "drpy2_shadow_needs_endpoint"
        else:
            route = "drpy2_shadow_needs_endpoint"
    elif "maccms" in tags:
        route = "maccms_probe"
    elif tags & {"jar_csp", "xbpq", "python", "catvod"}:
        route = "unsupported_adapter"
    else:
        route = "unsupported_other"

    return {
        "route": route,
        "reviewed_rule_url": reviewed_url,
        "content_lane": classify_content_lane(source, audited),
        "runtime_type": audited.get("runtime_type"),
        "runtime_tags": sorted(tags),
        "content_roles": sorted(roles),
        "testability": audited.get("testability"),
    }


def _adapter_version() -> str:
    explicit = os.environ.get("DRPY2_ADAPTER_VERSION", "").strip()
    if explicit:
        return explicit[:120]
    adapter = os.environ.get("DRPY2_ADAPTER", "").strip()
    return Path(adapter).name[:120] if adapter else "drpy-runner-v2"


def _is_platform_page(url: str) -> bool:
    try:
        host = (urlsplit(url).hostname or "").lower()
    except ValueError:
        return False
    return host in PLATFORM_PAGE_HOSTS


def classify_failure_stage(result: dict, test_type: str | None = None) -> dict:
    """Attach one stable failure stage without weakening media acceptance."""
    stage_type = test_type or str(result.get("test_type", "unknown"))
    error = str(result.get("error") or "").lower()
    if stage_type == "playurl" and _is_platform_page(str(result.get("play_url") or "")):
        result["success"] = 0
        result["error"] = "platform webpage rejected"
        result["failure_stage"] = "platform_page"
        result["failure_signature"] = "platform_page"
        result["failure_disposition"] = "non_media_url"
        return result
    if result.get("success") in (1, True):
        result["failure_stage"] = None
        return result
    if "timeout" in error or "timed out" in error:
        stage = f"{stage_type}_timeout"
    elif "placeholder" in error:
        stage = "placeholder_response"
    elif stage_type == "search" and not result.get("result_count"):
        stage = "search_empty" if not error else "search_runtime_error"
    elif stage_type == "detail" and not result.get("result_count"):
        stage = "detail_empty" if not error else "detail_runtime_error"
    elif stage_type == "episode" and not result.get("result_count"):
        stage = "episode_empty" if not error else "episode_runtime_error"
    elif stage_type == "playurl" and not result.get("play_url"):
        stage = "playurl_empty" if not error else "playurl_runtime_error"
    elif stage_type == "playback":
        if "non-media payload" in error:
            stage = "non_media_payload"
        elif "m3u8" in error and ("fetch" in error or "invalid" in error):
            stage = "media_manifest_failed"
        elif "no segments" in error:
            stage = "media_no_segments"
        elif result.get("segments_checked") and not result.get("segments_ok"):
            stage = "media_segment_failed"
        else:
            stage = "media_playback_failed"
    elif stage_type == "ffprobe":
        stage = (
            "duration_gate_failed"
            if result.get("ffprobe_success") and not result.get("duration_pass")
            else "ffprobe_failed"
        )
    else:
        stage = f"{stage_type}_failed"
    result["failure_stage"] = stage
    signature, disposition = classify_failure_signature(result, stage_type)
    result["failure_signature"] = signature
    result["failure_disposition"] = disposition
    return result


def classify_failure_signature(
    result: dict, test_type: str | None = None
) -> tuple[str, str]:
    """Return a stable second-level reason without changing pass/fail gates.

    The signature is deliberately based on bounded error markers instead of the
    complete error text, so reports remain aggregatable and do not persist URLs,
    tokens, or other upstream response details.
    """
    stage_type = test_type or str(result.get("test_type", "unknown"))
    error = str(result.get("error") or "").lower()

    if "drpy-node /api/:module endpoint" in error:
        return "drpy_endpoint_required", "configuration"
    if "invalid url" in error:
        return "invalid_url", "configuration"
    if stage_type == "search" and "t4 search returned an empty list" in error:
        return "t4_search_empty", "upstream_empty"
    if "t4 http 500" in error:
        return "t4_http_500", "upstream_server"
    if "timeout" in error or "timed out" in error:
        return "timeout", "transient_network"
    if "placeholder" in error:
        return "placeholder_response", "configuration"
    if "drpy2 runtime http 500" in error or "t4 http 500" in error:
        return "t4_http_500", "upstream_error"
    if "drpy2 search returned an empty list" in error or "t4 search returned an empty list" in error:
        return "search_empty", "empty_result"
    if not error:
        return f"{stage_type}_empty", "empty_result"
    return f"{stage_type}_runtime_other", "unknown"


def _evidence_json(result: dict) -> str:
    allowed = (
        "m3u8_ok",
        "segments_total",
        "segments_checked",
        "segments_ok",
        "segment_error_types",
        "ffprobe_valid",
        "ffprobe_success",
        "duration_pass",
        "duration_s",
        "quality_tier",
        "content_type",
        "latency_ms",
        "first_frame_ms",
        "ad_suspected",
        "discontinuity_count",
        "result_count",
        "failure_signature",
        "failure_disposition",
        # 方向②: playback 解析出的清晰度证据, 透传存档便于审计与回填
        "video_width",
        "video_height",
        "video_codec",
        "m3u8_width",
        "m3u8_height",
        "resolution",
        "bandwidth",
    )
    evidence = {key: result.get(key) for key in allowed if key in result}
    if str(result.get("test_type") or "") == "playurl":
        from ponyo_source_manager.probes.playback_audit import sanitize_playurl_evidence

        evidence.update(sanitize_playurl_evidence(result))
    return json.dumps(evidence, ensure_ascii=False, sort_keys=True)


def _rule_string(value) -> str:
    if not isinstance(value, str):
        return ""
    text = value.strip()
    if not text:
        return ""
    try:
        decoded = json.loads(text)
    except (TypeError, ValueError):
        return text
    return decoded.strip() if isinstance(decoded, str) else text


def select_rule_path(api, ext, origin="") -> str:
    """Select the executable rule, resolving drpy2's engine/rule pair by origin."""
    resolved = resolve_source_assets(str(origin or ""), api, ext, None)
    effective_api = _rule_string(resolved.get("effective_api"))
    effective_ext = _rule_string(resolved.get("effective_ext"))
    api_lower = effective_api.lower().split("?", 1)[0]
    if effective_ext and re.search(r"(?:^|/)drpy2(?:\.min)?\.js$", api_lower):
        return effective_ext
    return effective_api or effective_ext


def _run_drpy(
    rule_path: str,
    action: str,
    params: dict,
    *,
    runner_cmd="node",
    drpy_entry=None,
    timeout=25,
) -> dict:
    """调用 drpy2 Node 进程，返回解析后的 JSON 结果。

    可通过替换此函数实现 mock 测试。
    """
    drpy_entry = drpy_entry or os.environ.get("DRPY2_ENTRY", "drpy2/index.js")
    payload = json.dumps(
        {
            "rule": rule_path,
            "action": action,
            "params": params,
        },
        ensure_ascii=False,
    )
    try:
        result = subprocess.run(
            [runner_cmd, drpy_entry],
            input=payload,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        if result.returncode != 0:
            return {"success": False, "error": result.stderr.strip()[:500]}
        response = json.loads(result.stdout)
        serialized = json.dumps(response, ensure_ascii=False).lower()
        if "example.com/mock.m3u8" in serialized:
            return {
                "success": False,
                "error": "placeholder drpy2 response rejected in production",
            }
        return response
    except subprocess.TimeoutExpired:
        return {"success": False, "error": f"timeout after {timeout}s"}
    except (json.JSONDecodeError, Exception) as e:
        return {"success": False, "error": str(e)[:500]}


def run_drpy_search(rule_path: str, keyword: str, *, runner=_run_drpy) -> dict:
    """搜索测试：返回结果数和延迟。"""
    t0 = time.monotonic()
    result = runner(rule_path, "search", {"keyword": keyword})
    latency = int((time.monotonic() - t0) * 1000)
    items = result.get("list", [])
    return {
        "test_type": "search",
        "keyword": keyword,
        "success": 1 if (isinstance(items, list) and len(items) > 0) else 0,
        "result_count": len(items) if isinstance(items, list) else 0,
        "latency_ms": latency,
        "error": result.get("error"),
        "items": items,  # 供后续 detail 测试使用
    }


def run_drpy_detail(rule_path: str, item_id: str, *, runner=_run_drpy) -> dict:
    """详情测试：获取内容详情页。"""
    t0 = time.monotonic()
    result = runner(rule_path, "detail", {"id": item_id})
    latency = int((time.monotonic() - t0) * 1000)
    has_detail = bool(result.get("title") or result.get("vod_name"))
    return {
        "test_type": "detail",
        "keyword": item_id,
        "success": 1 if has_detail else 0,
        "result_count": 1 if has_detail else 0,
        "latency_ms": latency,
        "error": result.get("error"),
        "detail": result,
    }


def run_drpy_episode(rule_path: str, item_id: str, *, runner=_run_drpy) -> dict:
    """选集测试：获取播放集数列表。"""
    t0 = time.monotonic()
    result = runner(rule_path, "episode", {"id": item_id})
    latency = int((time.monotonic() - t0) * 1000)
    episodes = result.get("list", result.get("episodes", []))
    return {
        "test_type": "episode",
        "keyword": item_id,
        "success": 1 if (isinstance(episodes, list) and len(episodes) > 0) else 0,
        "result_count": len(episodes) if isinstance(episodes, list) else 0,
        "latency_ms": latency,
        "error": result.get("error"),
        "episodes": episodes,
    }


def run_drpy_playurl(rule_path: str, episode_flag: str, *, runner=_run_drpy) -> dict:
    """播放地址解析测试。"""
    t0 = time.monotonic()
    result = runner(rule_path, "play", {"flag": episode_flag})
    latency = int((time.monotonic() - t0) * 1000)
    play_url = result.get("url", result.get("play_url", ""))
    return {
        "test_type": "playurl",
        "keyword": episode_flag,
        "success": 1 if play_url else 0,
        "result_count": 1 if play_url else 0,
        "latency_ms": latency,
        "error": result.get("error"),
        "play_url": play_url,
        "header": result.get("header", result.get("headers", {})),
    }


import random

from ponyo_source_manager.probes import media_quality, playback


def run_full_chain(
    rule_path: str, keyword: str, db_path: str = "", fp: str = "", *, runner=_run_drpy
) -> list[dict]:
    """完整功能链测试：搜索 → 详情 → 选集 → 播放地址 → ffprobe + 真实播放。

    搜索/详情/选集/播放地址任一失败即停止后续；ffprobe（媒体质量）在拿到可播
    地址后即执行，与真实播放验证相互独立（解耦），避免高清/时长证据被播放验证
    结果卡死，提升 media_probe 覆盖。
    """
    results = []

    # 1. 搜索
    search = classify_failure_stage(run_drpy_search(rule_path, keyword, runner=runner))
    results.append(search)
    if not search["success"]:
        return results

    # 随机抽取1个内容
    items = search["items"]
    if not items:
        return results
    item = random.choice(items) if len(items) > 1 else items[0]
    item_id = item.get("id", item.get("vod_id", ""))
    if not item_id:
        return results

    # 2. 详情
    detail = classify_failure_stage(run_drpy_detail(rule_path, item_id, runner=runner))
    results.append(detail)
    if not detail["success"]:
        return results

    # 3. 选集
    episode = classify_failure_stage(
        run_drpy_episode(rule_path, item_id, runner=runner)
    )
    results.append(episode)
    if not episode["success"]:
        return results

    # 随机抽取1集，或者最新/旧集
    episodes_list = episode["episodes"]
    if not episodes_list:
        return results
    ep = random.choice(episodes_list)
    ep_flag = ep.get("url", ep.get("flag", ""))
    if not ep_flag:
        return results

    # 4. 播放地址
    playurl = classify_failure_stage(
        run_drpy_playurl(rule_path, ep_flag, runner=runner)
    )
    results.append(playurl)

    url = playurl.get("play_url", "")
    if not playurl["success"] or not url:
        return results

    play_headers = playurl.get("header", {})
    if not isinstance(play_headers, dict):
        play_headers = {}

    # 5. ffprobe 媒体质量测试（解耦：有可播地址即测，不依赖真实播放验证成功）
    if db_path and fp:
        type_info = media_quality.infer_content_type(
            item.get("vod_name", item.get("name", keyword)),
            detail.get("detail", {}),
            episode_count=len(episodes_list),
            source_hint=rule_path,
        )
        mq = media_quality.probe_and_save(
            db_path,
            fp,
            url,
            keyword,
            request_headers=play_headers or None,
            content_type=type_info["content_type"],
        )
        mq["content_type_confidence"] = type_info["confidence"]
        mq["content_type_evidence"] = type_info["evidence"]
        mq["test_type"] = "ffprobe"
        mq["keyword"] = keyword
        classify_failure_stage(mq)
        results.append(mq)

    # 6. 真实播放测试（独立于 ffprobe）
    t0 = time.monotonic()
    ext_str = item.get("ext", "")
    if not isinstance(ext_str, str):
        ext_str = json.dumps(ext_str)
    if play_headers:
        try:
            ext_data = json.loads(ext_str) if ext_str.startswith("{") else {}
        except json.JSONDecodeError:
            ext_data = {}
        ext_data["header"] = {**ext_data.get("header", {}), **play_headers}
        ext_str = json.dumps(ext_data, ensure_ascii=False)
    pb_res = playback.verify_playback(url, mode="deep", ext_str=ext_str)
    pb_res["test_type"] = "playback"
    pb_res["keyword"] = keyword
    classify_failure_stage(pb_res)
    results.append(pb_res)

    # 方向②: playback 在 deep 模式已用 ffprobe 解析出清晰度(width/height/codec)，
    # 但此前只存 ffprobe_valid 布尔。现把清晰度证据落进 media_probe，
    # 让通过播放验证的源即使第5步 ffprobe 未命中也能参与 hard_pass 画质门禁。
    # 仅当第5步未产出清晰度(ffprobe 失败/超时)时才回填, 避免重复计数。
    if db_path and fp and pb_res.get("success"):
        # type_info 在第5步 if db_path and fp 块内定义, 此处同条件必然已存在,
        # 但用 locals().get 防御未来条件变更导致的 NameError
        _maybe_save_playback_quality(
            db_path, fp, url, keyword, pb_res, locals().get("type_info")
        )

    return results


def _maybe_save_playback_quality(
    db_path: str,
    fp: str,
    url: str,
    keyword: str,
    pb_res: dict,
    type_info: dict | None,
) -> None:
    """把 playback 验证中解析出的清晰度写入 media_probe（补充画质证据）。

    数据来源优先级: ffprobe 实测(video_width/height) > m3u8 自标(m3u8_width/height)。
    用 media_quality.classify_quality 做方向无关分档(正确处理竖屏/宽幅)。

    时长门禁说明(2026-08-27 修正): playback 仅验证 1~3 个分片可读, 不验证总时长,
    无法判断是否为短流。此前武断设 duration_pass=1 会掩盖专项探测发现的真实短流,
    抬高 duration_pass_rate 造成误放行。现改为 duration_pass=NULL(不计入时长统计),
    compute_quality 已同步排除 duration_pass IS NULL 的记录——时长门禁完全由
    run_full_chain 第5步的专项时长探测(save_media_probe)负责, 回填只补清晰度。
    """
    # 同一 (fp,url) 若已有近1天的清晰度证据则跳过, 避免重复计数
    try:
        con = db_connect(db_path)
        has = con.execute(
            "SELECT 1 FROM media_probe WHERE fingerprint=? AND play_url=? "
            "AND quality_tier IS NOT NULL AND quality_tier != '' "
            "AND probed_at >= ? LIMIT 1",
            (fp, url, utc_cutoff_iso(days=1)),
        ).fetchone()
        con.close()
        if has:
            return
    except Exception:
        pass

    # 取清晰度: 优先 ffprobe 实测, 其次 m3u8 自标
    width = pb_res.get("video_width") or pb_res.get("m3u8_width") or 0
    height = pb_res.get("video_height") or pb_res.get("m3u8_height") or 0
    codec = pb_res.get("video_codec")
    if not (width and height):
        return  # 无清晰度信息, 不写

    source_kind = "ffprobe" if pb_res.get("video_width") else "m3u8_label"
    tier = media_quality.classify_quality(int(height), 0, width=int(width))
    content_type = (type_info or {}).get("content_type", "unknown")
    now = time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime())

    try:
        con = db_connect(db_path)
        con.execute(
            "INSERT INTO media_probe"
            "(fingerprint,content_title,play_url,width,height,video_codec,"
            "video_bitrate,audio_codec,frame_rate,duration_s,quality_tier,"
            "success,error,probed_at,content_type,min_duration_s,duration_pass,"
            "duration_reason,ffprobe_success)"
            " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (
                fp,
                keyword,
                url,
                int(width),
                int(height),
                codec,
                pb_res.get("bandwidth") or None,  # 用 m3u8 带宽近似码率
                None,   # audio_codec 未知
                None,   # frame_rate 未知
                None,   # duration_s 由专项时长探测负责
                tier,
                1,      # success: playback 已验证可播
                f"via_playback_{source_kind}",  # error 字段标记来源, 便于审计
                now,
                content_type,
                0,      # min_duration_s: 回填不测时长
                0,      # duration_pass: 占位0, 因 NOT NULL 约束不能写 NULL。
                        # 该记录 error='via_playback_*', compute_quality 在时长统计时
                        # 按此前缀排除, 故不参与 duration_pass_rate, 不会放行短流。
                f"playback_{source_kind}_quality",
                int(bool(pb_res.get("ffprobe_valid"))),
            ),
        )
        con.commit()
        con.close()
    except Exception:
        pass  # 清晰度回填失败不影响主流程


def save_results(
    db_path: str,
    fingerprint: str,
    results: list[dict],
    now: str | None = None,
    *,
    run_id: str | None = None,
    adapter_version: str | None = None,
) -> int:
    """将测试结果写入 drpy_test_result 表。"""
    now = now or _now()
    con = db_connect(db_path)
    columns = {row[1] for row in con.execute("PRAGMA table_info(drpy_test_result)")}
    extended = {
        "failure_stage",
        "run_id",
        "adapter_version",
        "evidence_json",
    } <= columns
    count = 0
    for r in results:
        if extended:
            con.execute(
                "INSERT INTO drpy_test_result"
                "(fingerprint,test_type,keyword,success,result_count,latency_ms,error,tested_at,"
                "failure_stage,run_id,adapter_version,evidence_json)"
                " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    fingerprint,
                    r["test_type"],
                    r.get("keyword"),
                    r["success"],
                    r.get("result_count"),
                    r.get("latency_ms"),
                    r.get("error"),
                    now,
                    r.get("failure_stage"),
                    run_id,
                    adapter_version,
                    _evidence_json(r),
                ),
            )
        else:
            con.execute(
                "INSERT INTO drpy_test_result"
                "(fingerprint,test_type,keyword,success,result_count,latency_ms,error,tested_at)"
                " VALUES(?,?,?,?,?,?,?,?)",
                (
                    fingerprint,
                    r["test_type"],
                    r.get("keyword"),
                    r["success"],
                    r.get("result_count"),
                    r.get("latency_ms"),
                    r.get("error"),
                    now,
                ),
            )
        count += 1
    con.commit()
    con.close()
    return count


def run_batch_test(
    db_path,
    keywords_path,
    *,
    runner=_run_drpy,
    report_path=None,
    now=None,
    deadline_seconds: float | None = None,
) -> dict:
    """对数据库中所有活跃源执行批量功能链测试。"""
    now = now or _now()
    if deadline_seconds is None:
        try:
            deadline_seconds = float(os.environ.get("PONYO_DRPY_DEADLINE_SECONDS", "2400.0"))
        except ValueError:
            deadline_seconds = 2400.0
    batch_started = time.monotonic()
    run_id = f"drpy-{uuid.uuid4().hex}"
    adapter_version = _adapter_version()
    keyword_profiles = load_keyword_profiles(keywords_path)
    con = db_connect(db_path)

    discovered_rows = con.execute("""
        SELECT DISTINCT n.fingerprint, r.api, r.ext, r.name, r.origin,
                        r.id, r.site_key, r.type, r.raw_json
        FROM norm_source n
        JOIN raw_source r ON n.raw_id = r.id
        LEFT JOIN list_state ls ON n.fingerprint = ls.fingerprint
        WHERE COALESCE(ls.state, 'candidate') != 'deny'
    """).fetchall()
    con.close()

    reviewed_drpy2_rules = load_drpy2_rule_map()
    backoff_fps = _backoff_fingerprints(db_path)
    routing_counts: Counter[str] = Counter()
    keyword_profile_counts: Counter[str] = Counter()
    routing_samples: dict[str, list[str]] = {}
    rows = []
    skipped_backoff = 0
    route_by_fp: dict[str, str] = {}
    for row in discovered_rows:
        fp, api, ext, name, origin, raw_id, site_key, source_type, raw_json = row
        routing = classify_drpy_route(
            {
                "id": raw_id,
                "origin": origin,
                "site_key": site_key,
                "name": name,
                "type": source_type,
                "api": api,
                "ext": ext,
                "raw_json": raw_json,
            },
            reviewed_drpy2_rules=reviewed_drpy2_rules,
        )
        route = routing["route"]
        routing_counts[route] += 1
        samples = routing_samples.setdefault(route, [])
        if len(samples) < 5:
            samples.append(str(name or site_key or fp[:12]))
        if route in {DRPY_EXECUTION_ROUTE, DRPY2_REVIEWED_ROUTE}:
            if fp in backoff_fps:
                skipped_backoff += 1
                continue
            route_by_fp[str(fp)] = route
            content_lane = routing["content_lane"]
            keyword_profile_counts[content_lane] += 1
            rows.append(
                (fp, api, ext, name, origin, content_lane, routing.get("reviewed_rule_url") or "")
            )

    summary = {
        "run_id": run_id,
        "adapter_version": adapter_version,
        "discovered_sources": len(discovered_rows),
        "total_sources": len(rows),
        "tested": 0,
        "passed": 0,
        "failed": 0,
        "skipped_backoff": skipped_backoff,
        "skipped_route_circuit": 0,
        "circuit_broken_routes": [],
        "routed_out": len(discovered_rows) - len(rows) - skipped_backoff,
        "stopped_early_deadline": False,
        "routing_counts": dict(sorted(routing_counts.items())),
        "keyword_profile_counts": dict(sorted(keyword_profile_counts.items())),
        "failure_stages": {},
        "failure_signatures": {},
    }
    failure_counts: Counter[str] = Counter()
    failure_signature_counts: Counter[str] = Counter()
    with db_connect(db_path) as run_con:
        has_run_table = run_con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='drpy_run'"
        ).fetchone()
        if has_run_table:
            run_con.execute(
                "INSERT INTO drpy_run"
                "(run_id,adapter_version,started_at,total_sources,"
                "discovered_sources,routing_counts_json,"
                "keyword_profile_counts_json) VALUES(?,?,?,?,?,?,?)",
                (
                    run_id,
                    adapter_version,
                    now,
                    len(rows),
                    len(discovered_rows),
                    json.dumps(summary["routing_counts"], ensure_ascii=False),
                    json.dumps(summary["keyword_profile_counts"], ensure_ascii=False),
                ),
            )
    # 4 级公平优先级队列：
    # 0 = allow 白名单或历史端到端可播（playback=1 且 ffprobe!=0）
    # 1 = 本地 drpy-node 规则（DRPY_EXECUTION_ROUTE）
    # 2 = 从未测试过的新源
    # 3 = 历史失败源（按最久未测时间升序轮转，避免每晚重复卡死在同一批规则）
    allow_fps: set[str] = set()
    playback_ok_fps: set[str] = set()
    last_tested_by_fp: dict[str, str] = {}
    empty_search_runs_by_fp: dict[str, int] = {}
    try:
        with db_connect(db_path) as hist_con:
            for (afp,) in hist_con.execute(
                "SELECT fingerprint FROM list_state WHERE state='allow'"
            ).fetchall():
                if afp:
                    allow_fps.add(str(afp))
            for hfp, pb_ok, ff_min, latest_at in hist_con.execute(
                "SELECT fingerprint, "
                "MAX(CASE WHEN test_type='playback' AND success=1 THEN 1 ELSE 0 END), "
                "COALESCE(MIN(CASE WHEN test_type='ffprobe' THEN success ELSE NULL END), 1), "
                "MAX(tested_at) "
                "FROM drpy_test_result GROUP BY fingerprint"
            ).fetchall():
                sfp = str(hfp)
                if pb_ok == 1 and ff_min == 1:
                    playback_ok_fps.add(sfp)
                last_tested_by_fp[sfp] = str(latest_at or "")
            for efp, empty_runs in hist_con.execute(
                "SELECT fingerprint, COUNT(DISTINCT run_id) "
                "FROM drpy_test_result "
                "WHERE test_type='search' AND success=0 AND run_id IS NOT NULL "
                "AND LOWER(COALESCE(error,'')) LIKE '%empty list%' "
                "GROUP BY fingerprint"
            ).fetchall():
                empty_search_runs_by_fp[str(efp)] = int(empty_runs or 0)
    except sqlite3.OperationalError:
        pass

    def _drpy_priority(r: tuple) -> tuple[int, str]:
        sfp = str(r[0])
        if sfp in allow_fps or sfp in playback_ok_fps:
            return (0, last_tested_by_fp.get(sfp, ""))
        if route_by_fp.get(sfp) == DRPY_EXECUTION_ROUTE:
            return (1, last_tested_by_fp.get(sfp, ""))
        if sfp not in last_tested_by_fp:
            return (2, "")
        if empty_search_runs_by_fp.get(sfp, 0) >= 2:
            return (4, last_tested_by_fp.get(sfp, ""))
        return (3, last_tested_by_fp.get(sfp, ""))

    rows.sort(key=_drpy_priority)

    try:
        route_circuit_threshold = int(os.environ.get("PONYO_DRPY_ROUTE_CIRCUIT_FAILS", "20"))
    except ValueError:
        route_circuit_threshold = 20
    route_passes: Counter[str] = Counter()
    route_fails: Counter[str] = Counter()
    broken_routes: set[str] = set()

    all_results = []

    for fp, api, ext, name, origin, content_lane, reviewed_rule_url in rows:
        if deadline_seconds and deadline_seconds > 0 and (time.monotonic() - batch_started) >= deadline_seconds:
            summary["stopped_early_deadline"] = True
            break
        current_route = route_by_fp.get(str(fp), "")
        if current_route and current_route in broken_routes:
            summary["skipped_route_circuit"] += 1
            continue
        rule_path = reviewed_rule_url or select_rule_path(api, ext, origin)
        if not rule_path:
            missing = classify_failure_stage(
                {
                    "test_type": "resolve",
                    "keyword": None,
                    "success": 0,
                    "result_count": 0,
                    "latency_ms": 0,
                    "error": "no executable rule path",
                }
            )
            save_results(
                db_path,
                fp,
                [missing],
                now=now,
                run_id=run_id,
                adapter_version=adapter_version,
            )
            failure_counts[missing["failure_stage"]] += 1
            failure_signature_counts[missing["failure_signature"]] += 1
            summary["tested"] += 1
            summary["failed"] += 1
            all_results.append(
                {
                    "fingerprint": fp,
                    "name": name,
                    "content_lane": content_lane,
                    "results": [missing],
                }
            )
            continue
        test_keywords = keyword_profiles.get(content_lane, keyword_profiles["general"])
        # 方向B: 词池 >3 时每源随机抽 3 个跑(保持单源测试成本不变),
        # 不同轮次命中不同节目, 多天累积铺开清晰度样本。词池=3 时全取。
        if len(test_keywords) > 3:
            test_keywords = random.sample(test_keywords, 3)
        all_chain_results = []
        source_success = True

        for kw in test_keywords:
            chain_results = run_full_chain(rule_path, kw, db_path, fp, runner=runner)
            save_results(
                db_path,
                fp,
                chain_results,
                now=now,
                run_id=run_id,
                adapter_version=adapter_version,
            )
            all_chain_results.extend(chain_results)
            for chain_result in chain_results:
                if chain_result.get("success") not in (1, True):
                    failure_counts[
                        chain_result.get("failure_stage") or "unclassified"
                    ] += 1
                    failure_signature_counts[
                        chain_result.get("failure_signature") or "unclassified"
                    ] += 1
            if not chain_results or not all(r["success"] for r in chain_results):
                source_success = False
            if (
                len(chain_results) == 1
                and chain_results[0].get("test_type") == "search"
                and not chain_results[0].get("success")
                and chain_results[0].get("failure_signature") in _FATAL_SEARCH_SIGNATURES
            ):
                break

        summary["tested"] += 1
        if source_success:
            summary["passed"] += 1
            if current_route:
                route_passes[current_route] += 1
        else:
            summary["failed"] += 1
            has_infra_err = any(
                cr.get("success") not in (1, True)
                and cr.get("failure_signature") not in ("search_empty", "t4_search_empty")
                and cr.get("failure_disposition") != "empty_result"
                for cr in all_chain_results
            )
            if current_route and has_infra_err:
                route_fails[current_route] += 1
                if (
                    route_circuit_threshold > 0
                    and route_passes[current_route] == 0
                    and route_fails[current_route] >= route_circuit_threshold
                    and current_route not in broken_routes
                ):
                    broken_routes.add(current_route)

        all_results.append(
            {
                "fingerprint": fp,
                "name": name,
                "content_lane": content_lane,
                "results": [
                    {
                        k: v
                        for k, v in r.items()
                        if k not in ("items", "detail", "episodes")
                    }
                    for r in all_chain_results
                ],
            }
        )

    summary["circuit_broken_routes"] = sorted(broken_routes)
    summary["failure_stages"] = dict(sorted(failure_counts.items()))
    summary["failure_signatures"] = dict(sorted(failure_signature_counts.items()))
    finished_at = _now()
    with db_connect(db_path) as run_con:
        has_run_table = run_con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='drpy_run'"
        ).fetchone()
        if has_run_table:
            run_con.execute(
                "UPDATE drpy_run SET finished_at=?,tested_sources=?,passed_sources=?,"
                "failed_sources=?,failure_counts_json=? WHERE run_id=?",
                (
                    finished_at,
                    summary["tested"],
                    summary["passed"],
                    summary["failed"],
                    json.dumps(summary["failure_stages"], ensure_ascii=False),
                    run_id,
                ),
            )

    if report_path:
        report = {
            "summary": summary,
            "generated_at": now,
            "routing_samples": routing_samples,
            "sources": all_results,
        }
        Path(report_path).parent.mkdir(parents=True, exist_ok=True)
        Path(report_path).write_text(
            json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
        )

    return summary


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--db", default=str(DATA_DIR / "sources.db"))
    p.add_argument("--keywords", default=str(CONFIG_DIR / "test_keywords.json"))
    p.add_argument("--report", default=str(REPORT_DIR / "drpy-test-report.json"))
    p.add_argument("--deadline-seconds", type=float, default=None)
    args = p.parse_args()
    result = run_batch_test(
        args.db,
        args.keywords,
        report_path=args.report,
        deadline_seconds=args.deadline_seconds,
    )
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
