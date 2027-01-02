# -*- coding: utf-8 -*-
"""临时/正式订阅生成：allow/hard_pass/candidate 混合按得分排序（默认上限 95 点播源）。

- 工具源仅保留豆瓣推荐（配置中心/本地视频不可用，剔除）
- 点播源：allow/hard_pass/candidate 全量按 total_score 降序（不分组）
- 源名字统一清洗：去 emoji/注释/数字序号前缀，┃→-；重名时保留原名

发布到与正式版相同的地址，后续源晋级后用正式 30 源版覆盖即可（连接地址不变）。
"""

import argparse
import hashlib
import json
import os
import re
import sqlite3
import time
import urllib.error
import urllib.request
import zipfile
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from typing import Any
from urllib.parse import parse_qsl, unquote, urlencode, urlsplit, urlunsplit
from ponyo_source_manager.publishing.category_taxonomy import (
    apply_site_category_overrides,
    ensure_official_platform_categories,
    load_host_whitelist,
    load_taxonomy,
    normalize_categories,
)
from ponyo_source_manager.publishing.generate_subscription import (
    _detect_top_categories as _detect_top_categories,
    _is_pure_adult_categories as _is_pure_adult_categories,
)
from ponyo_source_manager.core import net
from ponyo_source_manager.core.db import connect as db_connect
from ponyo_source_manager.publishing import generate_subscription as _gs

_DEFAULT_URLOPEN = urllib.request.urlopen


# 分类检测结果缓存：接口临时故障时回退到上次成功结果，避免分类栏退回“接口全显示”
_CACHE_FILE = (
    Path(os.environ.get("PONYO_ROOT", str(Path(__file__).resolve().parent.parent)))
    / "data"
    / "category-cache.json"
)


def _load_cache() -> dict[str, list[str]]:
    try:
        if _CACHE_FILE.exists():
            return json.loads(_CACHE_FILE.read_text(encoding="utf-8"))
    except Exception:
        pass
    return {}


def _save_cache(cache: dict[str, list[str]]) -> None:
    try:
        _CACHE_FILE.parent.mkdir(parents=True, exist_ok=True)
        _CACHE_FILE.write_text(json.dumps(cache, ensure_ascii=False), encoding="utf-8")
    except Exception:
        pass


# 成人分类名黑名单：无配置源净化分类时过滤（避免接口返回的成人分类出现在分类栏）
def _open_public_url(url: str, headers: dict[str, str], timeout: int = 6):
    """SSRF-guarded URL open that still honors monkeypatched urllib.request.urlopen in unit tests."""
    if urllib.request.urlopen is not _DEFAULT_URLOPEN:
        req = urllib.request.Request(url, headers=headers)
        return urllib.request.urlopen(req, timeout=timeout)
    safe_url = net.check_public_url(url, timeout=float(timeout))
    req = urllib.request.Request(safe_url, headers=headers)
    return net._ssrf_opener.open(req, timeout=timeout)


def _probe_live_url_has_channels(url: str, timeout: int = 6, min_channels: int = 5) -> bool:
    """实测直播列表 URL 是否返回足够的有效频道/流地址，拦截 0 频道空 M3U 头。"""
    try:
        with _open_public_url(url, {"User-Agent": "okhttp/3.8.1"}, timeout=timeout) as resp:
            if getattr(resp, "status", 200) >= 400:
                return False
            body = resp.read(200_000).decode("utf-8", "replace")
    except Exception:
        return False
    if not body or not body.strip():
        return False
    extinf_count = len(re.findall(r"(?m)^#EXTINF:", body))
    http_count = len(re.findall(r"(?m)^https?://", body))
    txt_count = len(re.findall(r",https?://", body))
    return max(extinf_count, http_count, txt_count) >= min_channels


def _probe_cms_status_and_format(api: str, timeout: int = 6) -> tuple[bool, bool, str | None]:
    """探测 CMS ?ac=list 接口是否死站(403/404/410/5xx)以及实际响应是否为 JSON。

    返回 (is_dead_http, is_json_payload, error_label)。
    """
    base = api.rstrip("/") + ("&" if "?" in api else "?")
    try:
        with _open_public_url(base + "ac=list", {"User-Agent": "okhttp/3.15"}, timeout=timeout) as resp:
            status = int(getattr(resp, "status", 200))
            if status in (403, 404, 410) or status >= 500:
                return True, False, f"HTTP {status} (okhttp/3.15)"
            body = resp.read(120_000).decode("utf-8", "replace").lstrip()
    except urllib.error.HTTPError as exc:
        if exc.code in (403, 404, 410) or exc.code >= 500:
            return True, False, f"HTTP {exc.code} (okhttp/3.15)"
        return False, False, f"HTTP {exc.code} (okhttp/3.15)"
    except Exception:
        return False, False, None
    if body.startswith("{"):
        try:
            payload = json.loads(body)
            if isinstance(payload, dict) and (
                isinstance(payload.get("class"), list) or isinstance(payload.get("list"), list)
            ):
                return False, True, None
        except Exception:
            pass
    return False, False, None


def _detect_cms_site(api: str, cache_entry: Any = None, max_cache_age_s: float = 86400.0) -> tuple[list[str] | None, bool, bool, str | None]:
    """并发检测单个 HTTP CMS 站点的顶级分类、是否死站、是否实际返回 JSON。
    优先命中 24h 内新鲜且通过白名单校验的缓存，否则合并为单次网络检测（连接失败立即快退）。"""
    from ponyo_source_manager.core.source_filters import (
        ALLOWED_OUTPUT_CATEGORIES,
        MUSIC_ALLOWED_CATEGORIES,
        is_adult_category_list,
        is_music_exempt_site,
    )
    if isinstance(cache_entry, dict):
        cached_cats = cache_entry.get("cats")
        at_raw = str(cache_entry.get("at") or "").strip()
        if isinstance(cached_cats, list) and cached_cats and at_raw:
            try:
                from datetime import datetime, timezone
                dt = datetime.fromisoformat(at_raw.replace("Z", "+00:00"))
                if dt.tzinfo is None:
                    dt = dt.replace(tzinfo=timezone.utc)
                is_music = is_music_exempt_site(api=api, categories=cached_cats)
                allowed_set = MUSIC_ALLOWED_CATEGORIES if is_music else ALLOWED_OUTPUT_CATEGORIES
                bad_cache, _ = is_adult_category_list(cached_cats, is_music_exempt=is_music)
                all_allowed = all(str(c).strip() in allowed_set for c in cached_cats)
                if not bad_cache and all_allowed and (datetime.now(timezone.utc) - dt).total_seconds() < max_cache_age_s:
                    cached_is_json = cache_entry.get("is_json")
                    if cached_is_json is None:
                        low_api = str(api or "").lower()
                        cached_is_json = ("/provide/vod" in low_api and "xml" not in low_api)
                    return list(cached_cats), False, bool(cached_is_json), None
            except Exception:
                pass
    is_dead, is_json, err = _probe_cms_status_and_format(api)
    if is_dead:
        return None, True, False, err
    cats = _detect_top_categories(api)
    return cats, False, is_json, err


def _fetch_json(url: str, timeout: int = 5) -> dict[str, Any] | None:
    try:
        with _open_public_url(url, {"User-Agent": "Mozilla/5.0"}, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8", "replace"))
    except Exception:
        return None


# 两级分类规则（与 App 端 DefaultConfig 保持一致，需同步修改）：
# 类型词 / 地区剧（…剧）/ 综艺地区（…综艺）/ 动漫地区（…动漫）→ 子分类；其余 → 顶级
# 工具源：豆瓣推荐 + 本地视频（配置中心暂时隐藏，不进入订阅）
EXEMPT_KEYS = {"drpy_js_豆瓣"}

# 暂不收录：央视大全（drpyS WASM 签名规则，App 端 QuickJS 无 WebAssembly，详情/播放不可用）
# 以及测试夹具源 public_domain_movies
BLOCKED_KEYS = {
    "drpyS_央视大全[官]",
    "public_domain_movies",
    "push_agent",
    "csp_BBB",
    "csp_wogg1",
    "csp_woog2",
    "xiaohezi_4k",
    "弹幕1",
    "木偶",
    "多多",
    "二小",
    "JD",
    "韩圈",
    "gao_七夜",
    "drpy_js_飞兔影视",
    "csp_酒吧影视",
    "xhz_短视频",
    "XBPQ_星辰",
    "奇优",
    "csp_Qiyou",
    "gao_drpy_js_蛋蛋剧",
    "csp_红狐狸影视",
    "永乐",
    "小鸭",
    "淘剧",
    "gao_drpy_js_B站影视",
    "gao_drpy_js_落攻阁影视",
    "gao_drpy_js_蛋蛋赞",
    "黄AV资源",
    "X细胞资源网采集接口",
    "魔爪资源采集网采集接口",
    "麒麟资源站全站采集接口",
    "蝙蝠",
    "迅游采集",
    "api_vnzyz_com",
}

# 官源（VIP 解析源）：腾讯/芒果/爱奇艺/优酷 官方源。它们 play 返回 VIP 页面地址 + jx 标记，
# 必须依赖可用解析器才能出流。策略：只有检测到"能出流的解析器"时才收录，否则不收录
# （避免用户在 App 里点进一个播放不了的源）。是否可用由 refresh_parsers.py 写入 top-parsers.json 的 has_working_parser 决定。
VIP_OFFICIAL_KEYS = {
    "drpyS_腾云驾雾[官]", "drpyS_百忙无果[官]",
    "drpyS_奇珍异兽[官]", "drpyS_优酷[官]",
}

# 官源 key → 平台 flag（用于按平台判断该官源是否有可用解析器）
VIP_OFFICIAL_FLAGS = {
    "drpyS_腾云驾雾[官]": "qq",
    "drpyS_百忙无果[官]": "mgtv",
    "drpyS_奇珍异兽[官]": "qiyi",
    "drpyS_优酷[官]": "youku",
}

# 4 平台视频源：(平台flag, 采集源 key, 官源 key)。官源(type-4,配合解析器)优先，该平台无可用解析器则用采集源(type-1,直链)顶上去。
PLATFORM_VIDEO = [
    ("爱奇艺", "qiyi", "iqiyizyapi.com", "drpyS_奇珍异兽[官]"),
    ("腾讯", "qq", None, "drpyS_腾云驾雾[官]"),
    ("芒果", "mgtv", "芒果资源", "drpyS_百忙无果[官]"),
    ("优酷", "youku", None, "drpyS_优酷[官]"),
]

# 固定置顶源：不参与评分/探测，直接注入（本地 drpyS 规则）
PINNED_SITES = [
    {
        "key": "drpyS_哔哩影视[官]",
        "name": "哔哩影视",
        "type": 4,
        "api": "http://127.0.0.1:5757/api/哔哩影视[官]?pwd=ponyo-local-drpy",
        "searchable": 1,
        "quickSearch": 1,
        "filterable": 1
    },
]


def _read_parser_state() -> dict:
    """读 refresh_parsers.py 的输出（含 has_working_parser 和 working_platforms）。"""
    try:
        sm_root = Path(os.environ.get("PONYO_ROOT", str(Path(__file__).resolve().parent.parent)))
        return json.loads((sm_root / "data" / "top-parsers.json").read_text(encoding="utf-8"))
    except Exception:
        return {}


def _has_working_parser() -> bool:
    """判断是否存在能真实出流的解析器。"""
    return bool(_read_parser_state().get("has_working_parser"))


def _platform_has_parser(flag: str) -> bool:
    """判断某个平台（flag）是否有能出流的解析器。"""
    return bool(_read_parser_state().get("working_platforms", {}).get(flag))


def _source_score(con, key: str) -> float:
    """按 site_key 或 name 查最新评分（无评分为 0）。"""
    row = con.execute(
        "SELECT COALESCE(s.total_score, 0) AS score FROM raw_source r "
        "LEFT JOIN dedup_group dg ON dg.primary_raw_id = r.id "
        "LEFT JOIN score_snapshot s ON s.fingerprint = dg.fingerprint "
        "WHERE r.site_key = ? OR r.name = ? ORDER BY s.scored_at DESC LIMIT 1",
        (key, key),
    ).fetchone()
    return float(row["score"]) if row else 0.0


def _load_platform_video(con) -> list[dict[str, Any]]:
    """4 平台视频源：官源(type-4,配合解析器)优先，该平台无可用解析器则用采集源(type-1,直链)顶上去。"""
    result: list[dict[str, Any]] = []
    for platform, flag, collect_key, official_key in PLATFORM_VIDEO:
        obj = None
        # 官源优先：该平台有可用解析器才收录官源
        if _platform_has_parser(flag):
            row = con.execute(
                "SELECT raw_json FROM raw_source WHERE site_key = ? LIMIT 1", (official_key,)
            ).fetchone()
            if row:
                try:
                    obj = json.loads(row["raw_json"])
                except Exception:
                    obj = None
        # 采集源兜底：该平台无解析器时用采集源(评分>0 表示探测过、直链可用)
        if obj is None and collect_key and _source_score(con, collect_key) > 0:
            row = con.execute(
                "SELECT raw_json FROM raw_source WHERE site_key = ? OR name = ? LIMIT 1",
                (collect_key, collect_key),
            ).fetchone()
            if row:
                try:
                    obj = json.loads(row["raw_json"])
                except Exception:
                    obj = None
        if obj is not None:
            result.append(obj)
    return result

# 类别配额：发布层保证“听歌/短视频”等类别只保留指定数量的最高分源。
# 无论 DB 中多少同类源晋级（candidate/allow），临时版与正式版订阅中每类最多出现 max 个。
CATEGORY_QUOTAS: dict[str, dict[str, Any]] = {
    "music": {
        "max": 1,
        "match": lambda s: (
            ("[听]" in str(s.get("name", "")))
            or ("音乐" in str(s.get("name", "")))
            or ("DJ" in str(s.get("name", "")))
            or ("MV" in str(s.get("name", "")))
            or ("听友" in str(s.get("name", "")))
        ),
    },
    "short_video": {
        "max": 1,
        "match": lambda s: ("短剧" in str(s.get("name", ""))) or ("短视频" in str(s.get("name", ""))),
    },
    # 小说 + 听书 合并为一类，只保留 1 个（按评分降序取最高分）
    "book_audio": {
        "max": 1,
        "match": lambda s: (
            str(s.get("类型", "") or "") in ("小说", "听书")
            or "小说" in str(s.get("name", "") or "")
            or "听书" in str(s.get("name", "") or "")
            or "读书" in str(s.get("name", "") or "")
            or "书坊" in str(s.get("name", "") or "")
        ),
    },
}


def _apply_category_quota(sites: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """按评分降序应用类别配额（调用方保证 sites 已按评分降序）。"""
    used = {key: 0 for key in CATEGORY_QUOTAS}
    kept: list[dict[str, Any]] = []
    for s in sites:
        cat = None
        for key, cfg in CATEGORY_QUOTAS.items():
            if cfg["match"](s):
                cat = key
                break
        if cat is not None:
            if used[cat] >= CATEGORY_QUOTAS[cat]["max"]:
                continue
            used[cat] += 1
        kept.append(s)
    return kept


# 同站点多入口去重：discovery 会从不同配置仓库采集同一站点的多个入口（不同 api 格式/线路），
# 发布层每组只保留评分最高的一个。新增同站别名时在此补充（域名已归一化，去 www. 前缀）。
SITE_GROUPS: list[list[str]] = [
    [
        "360zyzz.com",
        "360zy.com",
        "caiji.360zy.com",
        "360zy.tv",
        "360zy.net",
        "360zy0.com",
        "360zy1.com",
        "360zy2.com",
        "360zy3.com",
        "360zy4.com",
        "360zy5.com",
        "360zy6.com",
        "360zy7.com",
        "360zy8.com",
        "360zy9.com",
    ],
    [
        "cj.ffzyapi.com",
        "api.ffzyapi.com",
        "ffzyapi.com",
        "ffzy5.tv",
        "ffzy.tv",
        "ffzy3.tv",
        "ffzy4.tv",
        "yonghu.ffzyapi8.com",
        "ffzyapi8.com",
    ],
    [
        "cj.lziapi.com",
        "lziapi.com",
        "cj.lzcaiji.com",
        "lzizy1.com",
        "lzizy2.com",
        "lzizy3.com",
        "lzizy4.com",
        "lzizy5.com",
        "lzizy8.com",
        "lzzyapi.com",
    ],
    ["api.apibdzy.com", "apibdzy.com"],
    ["mdzyapi.com", "caiji.moduapi.cc", "moduapi.cc"],
    ["api.zuidapi.com", "zuidapi.com", "zuidazy.me", "zuidazy.co"],
    ["p2100.net"],
    ["bfzyapi.com", "apibfzy.com", "bfzy2.tv", "bf.xoxowin86cisyap.com"],
    [
        "caiji.dyttzyapi.com",
        "dyttzyapi.com",
        "dyttzy.tv",
        "dyttzy3.tv",
        "dyttzy5.tv",
        "api.dyttcj.com",
    ],
    ["jszyapi.com", "jisuziyuan.com", "jisuzy.com", "jisuzy1.com", "jszyapicj.com"],
    ["lovedan.net"],
    ["api.maoyanapi.top", "maoyanapi.top"],
    ["iqiyizyapi.com"],
    ["jyzyapi.com", "jinyingzy.com"],
    ["huyaapi.com", "huyazy.net"],
    ["api.ddapi.cc", "ddapi.cc"],
    ["api.guangsuapi.com", "guangsuapi.com"],
    ["cj.rycjapi.com", "rycjapi.com", "cj.rytvapi.com", "bycj.rytvapi.com", "rytvapi.com"],
    ["mujiziyuan00.com", "mujiziyuan07.com"],
    ["caiji.jjzyapi.com", "api.juliang.live"],
    ["cdn.dzzyapi.com", "dzzyapi.com"],
    ["hhzyapi.com", "haohuazy.com", "huohuzy.com"],
    ["apiyhzy.com", "m3u8.apiyhzy.com", "api.apiyhzy.com", "yhzy.cc"],
    ["subocaiji.com", "suboziyuan.net", "subocj.com"],
    ["hongniuzy2.com", "hongniuzy3.com"],
    ["taopianapi.com"],
    ["api.niuniuzy.me", "niuniuzy.me"],
    ["sdzyapi.com"],
    ["api.xinlangapi.com", "xinlangapi.com"],
    ["api.ukuapi88.com", "api.ukuapi.com", "ukuapi.com"],
    ["api.1080zyku.com", "1080zyku.com"],
    ["caiji.maotaizy.cc", "maotaizy.cc"],
    ["api.wujinapi.cc", "wujinapi.cc", "api.wujinapi.me", "wujinapi.me", "wujinapi.com"],
    ["feisuzyapi.com"],
    ["haiwaikan.com"],
    ["caiji.kuaichezy.org", "kuaichezy.org", "caiji.kczyapi.com", "kczyapi.com"],
    ["cj.yayazy.net", "yayazy.net"],
    ["wolongzyw.com", "collect.wolongzyw.com", "collect.wolongzy.cc"],
    ["mozhuazy.com"],
    ["tyyszy.com", "tyyszyapi.com"],
    ["apiyutu.com"],
    ["api.wwzy.tv", "wwzy.tv"],
    ["apilj.com"],
    ["apittzy.com"],
    ["hanjuzy.com"],
    ["ahjiuman.com"],
]


def _host_of(api: str) -> str | None:
    m = re.search(r"https?://([^/]+)", api or "")
    return m.group(1).lower().removeprefix("www.") if m else None


def _extract_maccms_from_flag(api: str) -> str | None:
    """提取 MacCMS 接口中的 from= 播放器标识（用于跨域名同片源镜像去重）。"""
    raw = str(api or "").strip()
    if not raw.startswith(("http://", "https://")):
        return None
    parts = urlsplit(raw)
    for k, v in parse_qsl(parts.query, keep_blank_values=False):
        if k.lower() == "from" and v.strip():
            return v.strip().lower()
    m = re.search(r"/from/([^/?#]+)", parts.path, flags=re.I)
    if m and m.group(1).strip():
        return m.group(1).strip().lower()
    return None


def _is_loopback_api(api: str) -> bool:
    """判断 API 是否指向本机回环地址（TV 终端不可达）。"""
    raw = str(api or "").strip().lower()
    if not raw:
        return False
    try:
        host = (urlsplit(raw).hostname or "").lower()
    except ValueError:
        host = ""
    return host in ("127.0.0.1", "localhost", "::1") or "127.0.0.1:" in raw or "localhost:" in raw


def _is_blocked_host(api: str) -> bool:
    """判断 API 是否命中成人/可疑/临时容器域名黑名单。"""
    host = _host_of(str(api or ""))
    if not host:
        return False
    low = host.lower().split(":")[0]
    return any(low == d or low.endswith("." + d) for d in BLOCKED_HOSTS)


def _normalize_site_type(site: dict[str, Any]) -> None:
    """归一化站点 type 字段：HTTP(S) 采集站将 'cms'/None 等非法值转为整数 1/0。"""
    if isinstance(site.get("type"), int) and not isinstance(site.get("type"), bool):
        return
    api = str(site.get("api", "") or "").strip()
    low_api = api.lower()
    if low_api.startswith(("http://", "https://")):
        site["type"] = 0 if "xml" in urlsplit(low_api).path else 1
    elif low_api.startswith("csp_"):
        site["type"] = 3
    else:
        raw_type = str(site.get("type", "") or "").strip().lower()
        if raw_type.isdigit():
            site["type"] = int(raw_type)
        elif raw_type == "xml":
            site["type"] = 0
        else:
            site["type"] = 1


_MIRROR_STEMS = ("360zy", "ffzy", "lzizy", "dyttzy", "bfzy", "jisuzy", "hongniuzy")
_NUMBERED_MIRROR_RE = re.compile(
    r"^(?:caiji\.|api\.|cj\.|m3u8\.)?([a-z0-9-]+?)\d+\.(com|net|tv|cc|xyz|top|me|org)$"
)


def _normalize_mirror_host(host: str) -> str:
    m = _NUMBERED_MIRROR_RE.match(host)
    if m and m.group(1) in _MIRROR_STEMS:
        return f"{m.group(1)}.{m.group(2)}"
    return host


def _apply_site_dedup(sites: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """同站点多入口去重：SITE_GROUPS、归一化域名、数字镜像、MacCMS from= 标识均只保留评分降序中的第一个。"""
    seen_groups: set[tuple[str, ...]] = set()
    seen_hosts: set[str] = set()
    seen_from_flags: set[str] = set()
    kept: list[dict[str, Any]] = []
    for s in sites:
        api = str(s.get("api", "") or "")
        raw_h = _host_of(api)
        if raw_h:
            raw_h = raw_h.split(":")[0]
        h = _normalize_mirror_host(raw_h) if raw_h else None
        from_flag = _extract_maccms_from_flag(api)
        group = None
        if raw_h:
            for g in SITE_GROUPS:
                if raw_h in g or (h and h in g):
                    group = tuple(g)
                    break
        if group is not None:
            if group in seen_groups:
                continue
            seen_groups.add(group)
        elif h and h not in ("127.0.0.1", "localhost"):
            if h in seen_hosts:
                continue
            seen_hosts.add(h)
        if from_flag and from_flag not in ("m3u8", "hls", "mp4"):
            if from_flag in seen_from_flags:
                continue
            seen_from_flags.add(from_flag)
        kept.append(s)
    return kept


_EMOJI_RE = re.compile(
    "[\U0001f000-\U0001faff\U00002600-\U000027bf\U0001f900-\U0001f9ff\U0000fe0f\U00002702-\U000027b0]"
)
_SEQ_RE = re.compile(r"^\d+-")
_TRAIL_NOTE_RE = re.compile(r"<=\S+")


_LATENCY_SUFFIX_RE = re.compile(r"[·•\s]*\d+\s*ms\b", re.I)
_COUNT_SUFFIX_RE = re.compile(r"[（(]\s*\d+\s*万\+?\s*[)）]")


def _is_allowed_local_drpys(site: dict[str, Any], drpys_dir: Path | None = None) -> bool:
    """允许通过客户端本地 DrpySServer (127.0.0.1:5757/api/<mod>) 加载的官方 type=4 源。"""
    if not isinstance(site, dict) or site.get("type") != 4:
        return False
    api = str(site.get("api", "") or "")
    if "127.0.0.1:5757/api/" not in api:
        return False
    if drpys_dir is None or not drpys_dir.is_dir():
        return True
    path = urlsplit(api).path
    if "/api/" not in path:
        return False
    mod = unquote(path.split("/api/", 1)[1]).strip()
    return bool(mod and (drpys_dir / f"{mod}.js").is_file())


def clean_name(name: str) -> str:
    """基础清洗：去零宽字符/emoji/变体选择符、去 (vpn) 等前缀注释、去延迟/数量尾巴、去 <= 尾部注释、┃→-、折叠空格。"""
    n = re.sub(r"[\u200b\u200c\u200d\ufeff]", "", str(name or ""))
    n = _EMOJI_RE.sub("", n)
    n = re.sub(r"[\ufe0e\ufe0f]", "", n)
    n = n.replace("(vpn)", "")
    n = _TRAIL_NOTE_RE.sub("", n)
    n = _LATENCY_SUFFIX_RE.sub("", n)
    n = _COUNT_SUFFIX_RE.sub("", n)
    n = re.sub(r"┃", "-", n)
    n = re.sub(r"\s+", " ", n).strip(" -·•|｜")
    return n


def strip_seq_prefix(name: str) -> str:
    """去掉开头的数字序号前缀（如 40-橘猫采集 → 橘猫采集；24-樱花 → 樱花）。"""
    return _SEQ_RE.sub("", name)


# 繁→简 常用字映射（命名规范：统一简体）
_TRAD_SIMPLE = {
    "風": "风",
    "資": "资",
    "無": "无",
    "盡": "尽",
    "雲": "云",
    "動": "动",
    "畫": "画",
    "書": "书",
    "聽": "听",
    "樂": "乐",
    "優": "优",
    "劇": "剧",
    "獨": "独",
    "臥": "卧",
    "網": "网",
    "點": "点",
    "歡": "欢",
    "騰": "腾",
    "駕": "驾",
    "異": "异",
    "獸": "兽",
    "櫻": "樱",
    "遠": "远",
    "欄": "栏",
    "寶": "宝",
    "讀": "读",
    "愛": "爱",
    "華": "华",
    "廣": "广",
    "體": "体",
    "導": "导",
    "載": "载",
    "連": "连",
    "線": "线",
    "數": "数",
    "據": "据",
    "庫": "库",
    "樓": "楼",
    "鳥": "鸟",
    "蘭": "兰",
    "龍": "龙",
    "貓": "猫",
    "鳳": "凤",
    "鵬": "鹏",
    "顆": "颗",
    "葉": "叶",
    "們": "们",
    "個": "个",
    "種": "种",
    "還": "还",
    "這": "这",
    "來": "来",
    "開": "开",
    "關": "关",
    "門": "门",
    "問": "问",
    "間": "间",
    "話": "话",
    "說": "说",
    "請": "请",
    "讓": "让",
    "將": "将",
    "樣": "样",
    "塊": "块",
    "條": "条",
    "裡": "里",
    "麵": "面",
    "飯": "饭",
    "飲": "饮",
    "館": "馆",
    "馬": "马",
    "車": "车",
    "魚": "鱼",
    "雞": "鸡",
    "鴨": "鸭",
    "視": "视",
    "頻": "频",
    "採": "采",
    "麼": "么",
    "務": "务",
    "業": "业",
    "國": "国",
    "長": "长",
    "東": "东",
    "臺": "台",
    "灣": "湾",
    "場": "场",
    "區": "区",
    "時": "时",
    "對": "对",
    "錯": "错",
    "實": "实",
    "現": "现",
    "發": "发",
    "後": "后",
    "進": "进",
    "過": "过",
    "達": "达",
    "應": "应",
    "當": "当",
    "會": "会",
    "沒": "没",
}


def _to_simple(name: str) -> str:
    return "".join(_TRAD_SIMPLE.get(c, c) for c in name)


# 域名 → 中文品牌（已知映射；未收录的域名保留清洗后短名）
_DOMAIN_ALIASES: list[tuple[str, str]] = [
    ("lovedan", "艾旦"),
    ("apibdzy", "百度"),
]


# 冗余词尾（按出现顺序截取第一个命中；去词尾后过短则保留原名）
_WORD_TAILS = [
    "资源站",
    "资源网",
    "资源",
    "影视站",
    "影视",
    "视频",
    "影院",
    "在线",
    "点播",
    "采集",
]


def normalize_name(name: str, is_builtin: bool) -> tuple[str, str]:
    """命名规范化，返回 (简短名, 回退名)。

    - 工具/内置源：仅基础清洗（保留「品牌-特性」结构）
    - 采集站/drpyS：删方括号标签、去 (DS)、去 -GH/-变体 后缀、去冗余词尾、去序号
    - 回退名用于重名时保留可辨性（去掉词尾后与其它源撞名时回退）
    """
    n = clean_name(name)
    n = _to_simple(n)
    if is_builtin:
        return n, n
    fallback = strip_seq_prefix(n)
    fallback = re.sub(r"\[[^\]]*\]", "", fallback).replace("(DS)", "").strip(" -·•|｜")
    fallback = re.sub(r"-(GH|变体)$", "", fallback, flags=re.I).strip(" -·•|｜")
    for alias_key, alias_name in _DOMAIN_ALIASES:
        if alias_key in fallback.lower():
            return alias_name, alias_name
    short = fallback
    for tail in _WORD_TAILS:
        if short.endswith(tail):
            remaining = short[: -len(tail)]
            # 去词尾后保留：至少 2 字符且（含汉字 或 至少 3 个 ASCII 字符，如 360）
            if len(remaining) >= 2 and (not remaining.isascii() or len(remaining) >= 3):
                short = remaining
            break
    short = short.strip(" -·•|｜")
    return (short or fallback), (fallback or n)


# 混合站分类白名单：接口含成人分类但主体正常的站点，注入 categories 只显示正常分类。
# 分类名按各站接口实际返回书写（精确匹配生效，不依赖 App 端归一化）。
def _inject_category_whitelist(obj: dict[str, Any]) -> None:
    """命中白名单域名的源注入 categories（统一字典归一化）。"""
    host = _host_of(str(obj.get("api", "") or ""))
    if not host:
        return
    tx = load_taxonomy()
    lowered = host.lower()
    for key, cats in load_host_whitelist().items():
        if lowered.endswith(key):
            obj["categories"] = normalize_categories(cats, tx).categories
            obj["category_provenance"] = "whitelist"
            return


# 成人 / 可疑 / 临时容器域名（严禁进入公开订阅）
BLOCKED_HOSTS = {
    "xingba222.com",
    "jipinvip.com",
    "mujiziyuan07.com",
    "mujiziyuan00.com",
    "mujiziyuan.com",
    "hgyx.vip",
    "agentos-app.run",
    "shayuapi.com",
    "shayuzy.com",
    "19q.cc",
    "hsckzy.xyz",
    "apiyutu.com",
}

# 国内不可用/冗余内置工具 API（禁止进入公开订阅）
BLOCKED_APIS = {
    "csp_config",
    "csp_youtube",
    "csp_local",
    "csp_localfile",
    "csp_market",
    "csp_push",
    "csp_securedanmu",
}


def _is_blocked_api(api: str) -> bool:
    """判断 API 是否命中禁止发布的内置工具/境外接口黑名单。"""
    return str(api or "").strip().lower() in BLOCKED_APIS

# 已确认失效的 MacCMS 域名（飘零/速博/无忧/官采/断连/反爬/关站）
DEAD_MACCMS_HOSTS = {
    "p2100.net",
    "subocaiji.com",
    "suboziyuan.net",
    "wyvod.com",
    "cj.jusj.top",
    "cmsyun2.qijiyun.vip",
    "hongniuzy2.com",
    "api.apibdzy.com",
    "apibdzy.com",
    "dd.jzcbed.xyz",
    "gnpt.net",
    "collect.wolongzyw.com",
    "api.000zy.com",
    "api.dbyunzy.com",
    "ukuzy.com",
    "8day.icu",
    "haowywz.com",
    "pz.v88.qzz.io",
    "rise.eu.org",
}

# 已确认失效的解析域名
DEAD_PARSE_HOSTS = {
    "player.mrgaocloud.com",
    "8090.la",
    "mfjx.iwsyy.xyz",
    "ylu.cc",
    "jx.m3u8.tv",
    "zy.qiaoji8.com",
    "api.wpsseo.cn",
    "api.tyun77.cn",
}

# 禁止发布到直播列表的轮播房 / 失效集合 / 纯 IPv6 列表
BLOCKED_LIVE_PATTERNS = (
    "ottiptv.cc",
    "虎牙一起看",
    "斗鱼一起看",
    "B站直播",
    "YY轮播",
    "范明明",
    "需开启V6",
)


def _extract_valid_jar_bytes(raw: bytes) -> bytes | None:
    """Return clean ZIP/JAR bytes containing classes.dex (supports image/txt polyglots)."""
    import io
    if not raw:
        return None
    buf = raw
    if not buf.startswith(b"PK\x03\x04"):
        pk = buf.find(b"PK\x03\x04")
        if pk < 0:
            return None
        buf = buf[pk:]
    if not zipfile.is_zipfile(io.BytesIO(buf)):
        return None
    try:
        with zipfile.ZipFile(io.BytesIO(buf)) as zf:
            names = zf.namelist()
            if not any(n.endswith(".dex") for n in names):
                return None
    except Exception:
        return None
    return buf


def _upsert_approved_jar_row(con: sqlite3.Connection | None, sha256: str, origin_url: str, now_iso: str, expires_iso: str) -> None:
    if con is None:
        return
    try:
        has_tbl = con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='dependency_asset_approval'"
        ).fetchone()
        if not has_tbl:
            return
        con.execute(
            "INSERT INTO dependency_asset_approval"
            "(content_sha256,asset_type,upstream_repo,upstream_commit,status,"
            "review_reason,approved_by,approved_at,expires_at,revoked_at,"
            "created_at,updated_at,upstream_path,git_blob_sha,provenance_verified_at) "
            "VALUES(?, 'jar', ?, 'self-hosted', 'approved', ?, 'generate_temp_subscription', ?, ?, NULL, ?, ?, NULL, NULL, ?) "
            "ON CONFLICT(content_sha256) DO UPDATE SET "
            "status='approved',expires_at=excluded.expires_at,revoked_at=NULL,updated_at=excluded.updated_at",
            (sha256, origin_url[:240], "auto self-hosted safe custom jar", now_iso, expires_iso, now_iso, now_iso, now_iso),
        )
        con.commit()
    except Exception:
        pass


def _self_host_custom_jars(
    sites: list[dict[str, Any]],
    sm_root: Path,
    con: sqlite3.Connection | None = None,
    *,
    base_url: str = "https://api.ponyo.fun",
    fetch_fn=None,
    danger_fn=None,
    native_guard_fn=None,
    spider_classes: set[str] | None = None,
) -> dict[str, int]:
    """Mirror safe external site JARs under data/approved-assets/jar/{sha256}.jar and rewrite URLs.

    Danger/native-guard JARs are NEVER left pointing at external URLs: if the main
    spider.jar provides the spider class, strip ``jar`` to rescue the site; otherwise drop it.
    """
    import urllib.error as _uerr
    from datetime import datetime as _dt, timedelta as _td, timezone as _tz
    stats = {
        "rewritten": 0,
        "cached": 0,
        "skipped_danger": 0,
        "rescued_danger": 0,
        "dropped_danger": 0,
        "failed": 0,
        "rescued_404": 0,
        "dropped_404": 0,
    }
    jar_dir = sm_root / "data" / "approved-assets" / "jar"
    jar_dir.mkdir(parents=True, exist_ok=True)
    map_path = jar_dir / "custom_jar_map.json"
    url_map: dict[str, dict[str, str]] = {}
    if map_path.is_file():
        try:
            url_map = json.loads(map_path.read_text(encoding="utf-8"))
            if not isinstance(url_map, dict):
                url_map = {}
        except Exception:
            url_map = {}

    if fetch_fn is None:
        try:
            import audit_type3_sources as _a3
            fetch_fn = lambda u: _a3._fetch(u, timeout=10, max_bytes=16 * 1024 * 1024)[2]
        except Exception:
            return stats
    if danger_fn is None:
        try:
            import audit_type3_sources as _a3
            danger_fn = _a3.is_dangerous_jar_bytes
        except Exception:
            danger_fn = lambda _b: (False, False, False)
    if native_guard_fn is None:
        try:
            import audit_type3_sources as _a3
            native_guard_fn = _a3.is_native_guard_jar_bytes
        except Exception:
            native_guard_fn = lambda _b: False

    def _handle_danger(site: dict[str, Any]) -> None:
        stats["skipped_danger"] += 1
        api_name = str(site.get("api") or "").strip()
        if spider_classes and api_name.startswith("csp_") and api_name[4:] in spider_classes:
            site.pop("jar", None)
            stats["rescued_danger"] += 1
            keep_sites.append(site)
        else:
            stats["dropped_danger"] += 1

    now = _dt.now(_tz.utc)
    now_iso = now.isoformat()
    expires_iso = (now + _td(days=90)).isoformat()
    dirty_map = False
    session_cache: dict[str, tuple[str, str] | None] = {}
    keep_sites: list[dict[str, Any]] = []

    for s in sites:
        raw_jar = str(s.get("jar") or "").strip()
        if not raw_jar:
            keep_sites.append(s)
            continue
        clean_url = raw_jar.split(";md5;", 1)[0].strip()
        if clean_url.startswith("img+"):
            clean_url = clean_url[4:].strip()
        low = clean_url.lower()
        if not clean_url.startswith(("http://", "https://")):
            keep_sites.append(s)
            continue
        if "api.ponyo.fun/assets/jar/" in low:
            keep_sites.append(s)
            continue
        if any(pat in low for pat in DANGEROUS_EXTERNAL_JAR_PATTERNS):
            _handle_danger(s)
            continue

        if clean_url not in session_cache:
            mapped = url_map.get(clean_url)
            reused = False
            if isinstance(mapped, dict) and mapped.get("sha256") and mapped.get("md5"):
                local_file = jar_dir / f"{mapped['sha256']}.jar"
                if local_file.is_file() and local_file.stat().st_size > 0:
                    try:
                        cached_bytes = local_file.read_bytes()
                        h_init, h_kill, h_pkg = danger_fn(cached_bytes)
                        if (h_init and (h_kill or h_pkg)) or native_guard_fn(cached_bytes):
                            session_cache[clean_url] = ("__DANGER__", "")
                        else:
                            _upsert_approved_jar_row(con, mapped["sha256"], clean_url, now_iso, expires_iso)
                            session_cache[clean_url] = (mapped["sha256"], mapped["md5"])
                            stats["cached"] += 1
                    except Exception:
                        _upsert_approved_jar_row(con, mapped["sha256"], clean_url, now_iso, expires_iso)
                        session_cache[clean_url] = (mapped["sha256"], mapped["md5"])
                        stats["cached"] += 1
                    reused = True
            if not reused:
                try:
                    raw_bytes = fetch_fn(clean_url)
                    jar_bytes = _extract_valid_jar_bytes(raw_bytes)
                    if not jar_bytes:
                        stats["failed"] += 1
                        session_cache[clean_url] = None
                    else:
                        has_init, has_kill, has_pkg = danger_fn(jar_bytes)
                        if (has_init and (has_kill or has_pkg)) or native_guard_fn(jar_bytes):
                            session_cache[clean_url] = ("__DANGER__", "")
                        else:
                            sha256 = hashlib.sha256(jar_bytes).hexdigest()
                            md5 = hashlib.md5(jar_bytes).hexdigest()
                            dest = jar_dir / f"{sha256}.jar"
                            if not dest.is_file():
                                tmp = dest.with_suffix(".jar.tmp")
                                tmp.write_bytes(jar_bytes)
                                os.replace(tmp, dest)
                            _upsert_approved_jar_row(con, sha256, clean_url, now_iso, expires_iso)
                            url_map[clean_url] = {"sha256": sha256, "md5": md5, "updated_at": now_iso}
                            dirty_map = True
                            session_cache[clean_url] = (sha256, md5)
                except _uerr.HTTPError as http_err:
                    if getattr(http_err, "code", None) in (404, 410):
                        session_cache[clean_url] = ("__DEAD_404__", "")
                    else:
                        stats["failed"] += 1
                        session_cache[clean_url] = None
                except Exception:
                    stats["failed"] += 1
                    session_cache[clean_url] = None

        entry = session_cache.get(clean_url)
        if entry == ("__DANGER__", ""):
            _handle_danger(s)
            continue
        if entry == ("__DEAD_404__", ""):
            api = str(s.get("api") or "").strip()
            if spider_classes and api.startswith("csp_") and api[4:] in spider_classes:
                s.pop("jar", None)
                stats["rescued_404"] += 1
                keep_sites.append(s)
            else:
                stats["dropped_404"] += 1
            continue
        if entry:
            sha256, md5 = entry
            s["jar"] = f"{base_url}/assets/jar/{sha256}.jar;md5;{md5}"
            stats["rewritten"] += 1
        keep_sites.append(s)

    sites[:] = keep_sites

    if dirty_map:
        try:
            tmp_m = map_path.with_suffix(".json.tmp")
            tmp_m.write_text(json.dumps(url_map, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            os.replace(tmp_m, map_path)
        except Exception:
            pass
    return stats


def _sync_spider_jar_md5(result: dict[str, Any], sm_root: Path) -> str | None:
    """用线上实际 approved spider.jar 的真实 MD5 覆盖 result['spider']，杜绝模板漂移。"""
    jar_path = sm_root / "data" / "approved-assets" / "jar" / "spider.jar"
    if not jar_path.is_file() or jar_path.stat().st_size <= 0:
        return None
    actual_md5 = hashlib.md5(jar_path.read_bytes()).hexdigest()
    raw_spider = str(result.get("spider") or "").strip()
    base_url = raw_spider.split(";md5;", 1)[0].strip() if raw_spider else ""
    if not base_url:
        base_url = "https://api.ponyo.fun/assets/jar/spider.jar"
    if "api.ponyo.fun/assets/jar/spider.jar" in base_url:
        result["spider"] = f"{base_url};md5;{actual_md5}"
        return actual_md5
    return None


def _clean_maccms_api_url(api: str) -> str:
    """移除 MacCMS HTTP(S) 接口 URL 中预带的多余 ac= 查询参数，避免客户端拼接出 ?ac=list&ac=detail。"""
    raw = str(api or "").strip()
    if not raw.startswith(("http://", "https://")):
        return raw
    parts = urlsplit(raw)
    host = (parts.hostname or "").lower()
    if host in ("127.0.0.1", "localhost"):
        return raw
    if not parts.query:
        return raw
    kept = [(k, v) for k, v in parse_qsl(parts.query, keep_blank_values=True) if k.lower() != "ac"]
    new_query = urlencode(kept, doseq=True)
    return urlunsplit((parts.scheme, parts.netloc, parts.path, new_query, parts.fragment))


def _is_dead_maccms_api(api: str) -> bool:
    from ponyo_source_manager.core.source_filters import is_blocked_or_dead_api
    if is_blocked_or_dead_api(api):
        return True
    host = _host_of(str(api or ""))
    if not host:
        return False
    low = host.lower()
    return any(low == d or low.endswith("." + d) for d in DEAD_MACCMS_HOSTS)


def _load_spider_jar_classes(sm_root: Path) -> set[str]:
    """解析 approved spider.jar 内 classes.dex 的 com.github.catvod.spider.* 类名。"""
    jar_path = sm_root / "data" / "approved-assets" / "jar" / "spider.jar"
    if not jar_path.is_file():
        return set()
    try:
        with zipfile.ZipFile(jar_path) as zf:
            if "classes.dex" not in zf.namelist():
                return set()
            dex = zf.read("classes.dex")
        matches = re.findall(rb"Lcom/github/catvod/spider/([A-Za-z0-9_]+);", dex)
        return {m.decode("ascii", "ignore") for m in matches if m}
    except Exception:
        return set()


def _filter_invalid_csp_and_drpys(
    sites: list[dict[str, Any]],
    spider_classes: set[str],
    drpys_dir: Path | None,
) -> tuple[list[dict[str, Any]], list[str], list[str]]:
    """过滤缺少 spider.jar 类的无自定义 jar csp_* 源，以及缺少本地 JS 文件的 127.0.0.1:5757 type=4 源。"""
    kept: list[dict[str, Any]] = []
    dropped_csp: list[str] = []
    dropped_drpys: list[str] = []
    check_drpys = bool(drpys_dir and drpys_dir.is_dir() and any(drpys_dir.glob("*.js")))
    for s in sites:
        api = str(s.get("api", "") or "").strip()
        key = str(s.get("key", "") or s.get("name", ""))
        if api.startswith("csp_") and not str(s.get("jar", "") or "").strip() and spider_classes:
            cls_name = api[4:]
            if cls_name not in spider_classes:
                dropped_csp.append(f"{key}({api})")
                continue
        if s.get("type") == 4 and "127.0.0.1:5757/api/" in api and check_drpys:
            path = urlsplit(api).path
            mod = unquote(path.split("/api/", 1)[1]).strip()
            if mod and not (drpys_dir / f"{mod}.js").is_file():
                dropped_drpys.append(f"{key}({mod})")
                continue
        kept.append(s)
    return kept, dropped_csp, dropped_drpys


# 已知触发 App ProtectedInitJar（Init + killProcess/System.exit/包名检测）拦截的危险第三方外链 JAR
DANGEROUS_EXTERNAL_JAR_PATTERNS = (
    "gitee.com/xiayede/tvbox/",
    "qist.wyfc.qzz.io/xiaosa/spider.jar",
    "raw.githubusercontent.com/qist/tvbox/refs/heads/master/jar/spider.jar",
    "gitee.com/starlinkapi/jar/raw/master/jar/new.jar",
    "raw.githubusercontent.com/tushen6/tomorrow/master/tvbox.jar",
    "maoystv/6/",
    "fxz250711.jar",
    "gaotianliuyun/gao/master/jar/pg.jar",
    "hackyjso/tvbox/main/jar/pg.jar",
)

# 已知被劫持/返回广告跳转页的 ext 域名
BLOCKED_EXT_HOSTS = {
    "45.125.46.61",
}

# 失效公告/引流占位站点名
PLACEHOLDER_SITE_NAMES = (
    "接口失效",
    "关注公众号",
    "弹幕测试",
)


def _load_auto_blocked_keys(sm_root: Path, max_age_days: int = 7) -> set[str]:
    """加载定时 type=3 审计生成的自动黑名单（过期或损坏则忽略，保护已救活的 4K 源）。"""
    path = sm_root / "data" / "type3-auto-block.json"
    if not path.is_file():
        return set()
    try:
        from datetime import datetime, timezone
        payload = json.loads(path.read_text(encoding="utf-8"))
        gen_at = str(payload.get("generated_at") or "").replace("Z", "+00:00")
        if gen_at:
            dt = datetime.fromisoformat(gen_at)
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=timezone.utc)
            if (datetime.now(timezone.utc) - dt).total_seconds() > max_age_days * 86400:
                return set()
        raw_keys = payload.get("blocked_keys") or []
        force_keys = {str(k).strip() for k in (payload.get("force_blocked_keys") or []) if str(k).strip()}
        protected = {"快映", "虎斑", "指南"}
        normal_blocked = {
            str(k).strip()
            for k in raw_keys
            if str(k).strip() and str(k).strip() not in protected
        }
        return normal_blocked | force_keys
    except Exception:
        return set()


def _sanitize_and_filter_sites(
    sites: list[dict[str, Any]],
    spider_classes: set[str],
    extra_blocked_keys: set[str] | None = None,
) -> tuple[list[dict[str, Any]], list[str], list[str]]:
    """救活可走主 spider.jar 的 4K 网盘源，并过滤已知无分类/不兼容/占位源。"""
    blocked_keys = BLOCKED_KEYS | (extra_blocked_keys or set())
    kept: list[dict[str, Any]] = []
    rescued_notes: list[str] = []
    dropped_notes: list[str] = []
    for raw_site in sites:
        s = dict(raw_site)
        key = str(s.get("key", "") or "").strip()
        name = str(s.get("name", "") or "").strip()
        api = str(s.get("api", "") or "").strip()
        low_api = api.lower()
        jar = str(s.get("jar", "") or "").strip()
        low_jar = jar.lower()
        ext = s.get("ext", "")
        site_type = s.get("type")
        label = name or key or api

        if key in blocked_keys or _is_blocked_api(api):
            dropped_notes.append(f"{label}(blocked)")
            continue
        if any(name == p or name.startswith(p) for p in PLACEHOLDER_SITE_NAMES):
            dropped_notes.append(f"{label}(placeholder)")
            continue
        if low_api.endswith(".py") or key.lower().startswith("py_"):
            dropped_notes.append(f"{label}(python_spider)")
            continue
        if key in ("LiveAiDouYu",) or "斗鱼-直播" in name:
            dropped_notes.append(f"{label}(non_vod_live)")
            continue
        if site_type in (0, 1) and jar:
            s.pop("jar", None)
        if site_type in (0, 1, 2):
            for dirty_key in ("isActive", "tags", "group"):
                s.pop(dirty_key, None)
        if api.startswith("./") or (isinstance(ext, str) and ext.strip().startswith("./")):
            dropped_notes.append(f"{label}(relative_path)")
            continue
        if (
            site_type == 3
            and low_api.startswith(("http://", "https://"))
            and urlsplit(low_api).path.endswith(".json")
        ):
            dropped_notes.append(f"{label}(json_as_type3_api)")
            continue
        if isinstance(ext, str) and ext.strip().startswith(("http://", "https://")):
            ext_host = _host_of(ext.strip())
            if ext_host and ext_host.split(":")[0] in BLOCKED_EXT_HOSTS:
                dropped_notes.append(f"{label}(blocked_ext_host)")
                continue

        if jar and site_type == 3 and api.endswith("Guard") and "spider.jar" not in low_jar:
            dropped_notes.append(f"{label}(native_guard_jar)")
            continue
        if jar and any(pat in low_jar for pat in DANGEROUS_EXTERNAL_JAR_PATTERNS):
            if api.startswith("csp_") and (not spider_classes or api[4:] in spider_classes):
                s.pop("jar", None)
                extra: list[str] = []
                if api == "csp_4KZhinan" and not s.get("ext"):
                    s["ext"] = {"site": ["https://4kzn.cc", "https://4kzn.com"]}
                    extra.append("set_ext")
                if key == "快映" and api == "csp_PanWebShare":
                    if isinstance(s.get("ext"), dict) and isinstance(s["ext"].get("site"), list):
                        backup = "http://38.76.197.172:12521"
                        if backup not in s["ext"]["site"]:
                            s["ext"]["site"] = list(s["ext"]["site"]) + [backup]
                            extra.append("add_backup")
                suffix = f"+{','.join(extra)}" if extra else ""
                rescued_notes.append(f"{label}(strip_danger_jar{suffix})")
            else:
                dropped_notes.append(f"{label}(dangerous_jar)")
                continue

        kept.append(s)
    return kept, rescued_notes, dropped_notes


def _filter_lives(lives: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """剔除轮播房与已知失效直播订阅。"""
    out: list[dict[str, Any]] = []
    for entry in lives:
        name = str(entry.get("name", "") or "")
        url = str(entry.get("url", "") or "")
        if any(pat in name or pat in url for pat in BLOCKED_LIVE_PATTERNS):
            continue
        out.append(entry)
    return out


def _clean_parses(parses: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """剔除已知失效解析域名并按规范化 URL 去重。"""
    seen_urls: set[str] = set()
    out: list[dict[str, Any]] = []
    for p in parses:
        url = str(p.get("url", "") or "").strip()
        if not url:
            continue
        host = _host_of(url)
        if host and any(host == d or host.endswith("." + d) for d in DEAD_PARSE_HOSTS):
            continue
        norm_url = url.lower().rstrip("/")
        if norm_url in seen_urls:
            continue
        seen_urls.add(norm_url)
        out.append(p)
    return out


def _load_sites(con, limit: int) -> list[dict[str, Any]]:
    """三状态混合按评分降序取源（指纹去重，primary_raw_id 对应 raw_json）。"""
    rows = con.execute(
        """
        WITH LatestScores AS (
            SELECT fingerprint, total_score,
                   ROW_NUMBER() OVER(PARTITION BY fingerprint ORDER BY scored_at DESC) as rn
            FROM score_snapshot
        )
        SELECT ls.state, r.raw_json, s.total_score
        FROM list_state ls
        JOIN dedup_group dg ON ls.fingerprint = dg.fingerprint
        JOIN raw_source r ON dg.primary_raw_id = r.id
        LEFT JOIN LatestScores s ON ls.fingerprint = s.fingerprint AND s.rn = 1
        WHERE ls.state IN ('allow', 'hard_pass', 'candidate')
        ORDER BY COALESCE(s.total_score, 0) DESC
        LIMIT ?
        """,
        (limit,),
    ).fetchall()
    sites = []
    seen = set()
    for r in rows:
        try:
            obj = json.loads(r["raw_json"])
        except Exception:
            continue
        key = str(obj.get("key", ""))
        if not key or key in seen:
            continue
        if key in BLOCKED_KEYS:
            continue
        raw_api = str(obj.get("api", "") or "")
        if (
            _is_dead_maccms_api(raw_api)
            or _is_blocked_host(raw_api)
            or (_is_loopback_api(raw_api) and not _is_allowed_local_drpys(obj))
            or _is_blocked_api(raw_api)
        ):
            continue
        obj["api"] = _clean_maccms_api_url(raw_api)
        # 该平台无可用解析器时，官源（VIP 解析源）不收录（按平台逐判，不全局一刀切）
        flag = VIP_OFFICIAL_FLAGS.get(key)
        if flag and not _platform_has_parser(flag):
            continue
        seen.add(key)
        _inject_category_whitelist(obj)
        sites.append(obj)
    return sites


def _jar_usable(obj: dict[str, Any]) -> bool:
    """过滤不可访问的 jar（本机地址）。纯 API 源（无 jar）直接可用。"""
    jar = str(obj.get("jar", "") or "")
    if not jar:
        return True
    low = jar.lower()
    if "127.0.0.1" in low or "localhost" in low:
        return False
    if not jar.startswith("http"):
        return False
    return True


def _assign_names(sites: list[dict[str, Any]]) -> None:
    """命名规范化 + 重名回退：
    简短名唯一直接用；简短名冲突时回退到保留词尾版；仍冲突用基础清洗名。
    不引入数字序号前缀。
    PINNED_SITES 固定源保留原名（品牌名如 玩偶┃免扫，不参与清洗）。
    """
    _pinned_keys = {p["key"] for p in PINNED_SITES}
    normalized = []
    for s in sites:
        if s.get("key") in _pinned_keys:
            normalized.append((str(s.get("name", "") or ""), str(s.get("name", "") or "")))
            continue
        api = str(s.get("api", "") or "")
        is_builtin = api.startswith("csp_") or api.startswith("./")
        normalized.append(normalize_name(str(s.get("name", "") or ""), is_builtin))
    short_counts: dict[str, int] = {}
    fallback_counts: dict[str, int] = {}
    for short, fallback in normalized:
        short_counts[short] = short_counts.get(short, 0) + 1
        fallback_counts[fallback] = fallback_counts.get(fallback, 0) + 1
    used_short: set[str] = set()
    for s, (short, fallback) in zip(sites, normalized):
        # 评分降序：第一个使用简短名（最高分源优先），其余回退到保留词尾版
        if short not in used_short:
            used_short.add(short)
            s["name"] = short.strip(" -·•|｜")
        elif fallback_counts[fallback] == 1:
            s["name"] = fallback.strip(" -·•|｜")
        else:
            s["name"] = clean_name(str(s.get("name", "") or "")).strip(" -·•|｜")


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--db", required=True)
    p.add_argument(
        "--template",
        required=True,
        help="顶层结构模板（仓库根 subscription/ponyo.json）",
    )
    p.add_argument("--output", required=True)
    p.add_argument("--limit", type=int, default=100, help="点播源数量上限")
    p.add_argument("--no-self-host-jars", action="store_true", help="跳过外链自定义 JAR 自托管改写")
    args = p.parse_args()

    template = json.loads(Path(args.template).read_text(encoding="utf-8"))
    con = db_connect(args.db)
    con.row_factory = sqlite3.Row

    # 1. 工具源：仅豆瓣推荐（从模板提取）
    tool_sites = [s for s in template.get("sites", []) if s.get("key") in EXEMPT_KEYS]

    # 2. 点播源：三状态混合按分排序，过滤本机 jar，取前 limit
    #    取 limit*5 再配额过滤，保证类别配额后仍能补满 limit
    vod_sites = [
        s for s in _load_sites(con, max(args.limit * 12, 1200)) if _jar_usable(s)
    ]
    sm_root = Path(os.environ.get("PONYO_ROOT", str(Path(__file__).resolve().parent.parent)))
    spider_classes = _load_spider_jar_classes(sm_root)
    drpys_dir = sm_root / "drpys" / "js"
    # 清洗 platform_video 源的 API（剥离 ?ac=list 并跳过死站/黑名单/非 drpyS 本机回环地址）
    platform_sites = []
    for _ps in _load_platform_video(con):
        _ps_api = str(_ps.get("api", "") or "")
        if (
            _is_dead_maccms_api(_ps_api)
            or _is_blocked_host(_ps_api)
            or (_is_loopback_api(_ps_api) and not _is_allowed_local_drpys(_ps, drpys_dir))
        ):
            continue
        _ps["api"] = _clean_maccms_api_url(_ps_api)
        platform_sites.append(_ps)
    # 发布层规则：4 平台视频源(官源优先/采集兜底) 置顶 → 过滤黑名单/非 drpyS 本机回环 → 按 key 去重 → 同站点去重 → 命名规范化 → 类别配额 → 取前 limit
    vod_sites = [
        _s for _s in (platform_sites + PINNED_SITES + vod_sites)
        if not _is_blocked_host(str(_s.get("api", "") or ""))
        and (not _is_loopback_api(str(_s.get("api", "") or "")) or _is_allowed_local_drpys(_s, drpys_dir))
    ]
    tool_sites = [
        _s for _s in tool_sites
        if not _is_blocked_host(str(_s.get("api", "") or ""))
        and (not _is_loopback_api(str(_s.get("api", "") or "")) or _is_allowed_local_drpys(_s, drpys_dir))
    ]
    auto_blocked = _load_auto_blocked_keys(sm_root)
    if auto_blocked:
        print(f"[type3-auto-block] 加载自动黑名单 {len(auto_blocked)} 个: {sorted(auto_blocked)}")
    vod_sites, _rescued_vod, _sanitized_dropped = _sanitize_and_filter_sites(
        vod_sites, spider_classes, extra_blocked_keys=auto_blocked
    )
    if _rescued_vod:
        print(f"[jar-rescue] 救活 4K/自定义 JAR 源 {len(_rescued_vod)} 个: {_rescued_vod}")
    if _sanitized_dropped:
        print(f"[site-sanitize] 过滤无分类/不兼容/占位源 {len(_sanitized_dropped)} 个: {_sanitized_dropped}")
    tool_sites, _drop_tool_csp, _drop_tool_drpys = _filter_invalid_csp_and_drpys(tool_sites, spider_classes, drpys_dir)
    vod_sites, _drop_vod_csp, _drop_vod_drpys = _filter_invalid_csp_and_drpys(vod_sites, spider_classes, drpys_dir)
    if _drop_tool_csp or _drop_vod_csp:
        print(f"[spider-check] 剔除 spider.jar 缺失类的 csp 源: {_drop_tool_csp + _drop_vod_csp}")
    if _drop_tool_drpys or _drop_vod_drpys:
        print(f"[drpys-check] 剔除 drpys/js 缺失规则的 type=4 源: {_drop_tool_drpys + _drop_vod_drpys}")
    _seen_keys: set[str] = set()
    _deduped: list[dict[str, Any]] = []
    for _s in vod_sites:
        _k = str(_s.get("key", ""))
        if _k and _k in _seen_keys:
            continue
        if _k:
            _seen_keys.add(_k)
        _deduped.append(_s)
    vod_sites = _deduped
    vod_sites = _apply_site_dedup(vod_sites)
    def _persist_adult_denylist(db_con: sqlite3.Connection, adult_sites: list[dict[str, Any]], now_ts: str) -> int:
        if not adult_sites:
            return 0
        fps: set[str] = set()
        for site_obj in adult_sites:
            skey = str(site_obj.get("key") or "").strip()
            sapi = str(site_obj.get("api") or "").strip()
            if skey:
                for row in db_con.execute(
                    "SELECT DISTINCT n.fingerprint FROM norm_source n "
                    "JOIN raw_source r ON r.id = n.raw_id WHERE r.site_key = ?",
                    (skey,),
                ).fetchall():
                    fps.add(str(row[0]))
            if sapi.startswith(("http://", "https://")):
                for row in db_con.execute(
                    "SELECT DISTINCT n.fingerprint FROM norm_source n "
                    "JOIN raw_source r ON r.id = n.raw_id WHERE r.api = ?",
                    (sapi,),
                ).fetchall():
                    fps.add(str(row[0]))
        if not fps:
            return 0
        db_con.executemany(
            "INSERT OR REPLACE INTO list_state(fingerprint, state, reason, updated_at) "
            "VALUES(?, 'deny', 'adult_auto_block', ?)",
            [(fp, now_ts) for fp in fps],
        )
        db_con.commit()
        return len(fps)

    from datetime import datetime as _dt, timezone as _tz
    _now_iso = _dt.now(_tz.utc).isoformat()
    _adult_blocked_records: list[dict[str, Any]] = []
    _adult_tokens = list(dict.fromkeys([str(k) for k in load_taxonomy().get("adult_deny", [])] + ["杏吧", "母鸡", "极品资源"]))
    # 清洗名前先做一次原始 name/key/api 成人过滤，避免 _assign_names() 剥掉 🔞 导致漏网
    _before_pre_adult = list(vod_sites)
    vod_sites, _pre_adult_dropped = _gs._filter_adult_sites(vod_sites, _adult_tokens)
    if _pre_adult_dropped:
        _kept_ids = {id(x) for x in vod_sites}
        _adult_blocked_records.extend(x for x in _before_pre_adult if id(x) not in _kept_ids)
        print(f"[adult-filter] 预清洗剔除 {len(_pre_adult_dropped)} 个成人源: {_pre_adult_dropped}")
    vod_sites = vod_sites[: args.limit * 2]
    _assign_names(vod_sites)
    # 两级分类净化：对所有采集站源检测顶级分类并注入 categories（覆盖旧配置）
    # 顶级分类 + 成人名过滤 + 无子分类顶级的内容检测；检测失败回退缓存，无缓存保持原配置
    # drpy 本地代理 / csp_* 内置类 / 非 http 协议：分类无法通过 ac=list 检测，
    # 直接注入通用分类避免客户端"无分类"显示
    DRPY_DEFAULT_CATS = ["电影", "电视剧", "综艺", "动漫"]
    for s in vod_sites:
        api = str(s.get("api", "") or "")
        if not api.startswith("http") or "127.0.0.1" in api or "localhost" in api:
            if not s.get("categories"):
                s["categories"] = list(DRPY_DEFAULT_CATS)
                s["category_provenance"] = "default_drpy"

    from ponyo_source_manager.core.source_filters import (
        ALLOWED_OUTPUT_CATEGORIES as _ALLOWED_OUT_CATS,
        MUSIC_ALLOWED_CATEGORIES as _MUSIC_CATS,
        is_adult_category_list as _is_adult_cat_list,
        is_music_exempt_site as _is_music_exempt,
    )
    cache = _load_cache()
    _pure_adult_keys: set[str] = set()  # 被判定为纯色情/野生分类站的源 key（整源剔除）
    _dead_http_keys: set[str] = set()   # 实测 403/404/410/5xx 或 XML 无分类死站 key（整源剔除）
    with ThreadPoolExecutor(max_workers=12) as ex:
        futs = {
            ex.submit(_detect_cms_site, str(s.get("api", "") or ""), cache.get(str(s.get("api", "") or ""))): s
            for s in vod_sites
            if str(s.get("api", "") or "").startswith("http")
            and "127.0.0.1" not in str(s.get("api", ""))
            and "localhost" not in str(s.get("api", ""))
        }
        for f in as_completed(futs):
            s = futs[f]
            api = str(s.get("api", "") or "")
            cats, is_dead, is_json, err_label = f.result()
            if is_json and s.get("type") in (0, 2, 3):
                print(f"[cms-fix] 矫正类型 type={s.get('type')} -> 1 (实际返回 JSON): {s.get('name')} ({api})")
                s["type"] = 1
            if is_dead and not cats:
                print(f"[cms-dead] 剔除实测死站 ({err_label}): {s.get('name')} ({api})")
                _dead_http_keys.add(str(s.get("key", "")))
                cache.pop(api, None)
                continue
            entry = cache.get(api)
            if cats:
                is_music = _is_music_exempt(name=str(s.get("name") or ""), key=str(s.get("key") or ""), api=api, categories=cats)
                bad_cats, bad_reason = _is_adult_cat_list(cats, is_music_exempt=is_music)
                if bad_cats:
                    print(f"[adult-filter] 拦截异常/成人分类源 ({bad_reason}): {s.get('name')} ({api}) cats={cats[:6]}")
                    _pure_adult_keys.add(str(s.get("key", "")))
                    _adult_blocked_records.append(s)
                    cache.pop(api, None)
                    continue
                allowed_set = _MUSIC_CATS if is_music else _ALLOWED_OUT_CATS
                cats = [c for c in cats if str(c).strip() in allowed_set]
                if not cats:
                    _pure_adult_keys.add(str(s.get("key", "")))
                    _adult_blocked_records.append(s)
                    cache.pop(api, None)
                    continue
                s["categories"] = cats
                s["category_provenance"] = "detected"
                cache[api] = {"sig": "", "at": _now_iso, "cats": cats, "is_json": bool(is_json)}
                continue
            # cats 为 None：区分「纯色情/野生分类整源剔除」与「接口故障/无分类」。
            declared_names = [
                str(x) for x in (s.get("categories") or []) if str(x).strip()
            ]
            if not declared_names and isinstance(entry, dict):
                declared_names = [str(x) for x in (entry.get("cats") or [])]
            elif not declared_names and isinstance(entry, list):
                declared_names = [str(x) for x in entry]
            is_music = _is_music_exempt(name=str(s.get("name") or ""), key=str(s.get("key") or ""), api=api, categories=declared_names)
            bad_decl, _ = _is_adult_cat_list(declared_names, is_music_exempt=is_music) if declared_names else (False, "")
            is_pure_adult = (api in _gs.PURE_ADULT_APIS) or bad_decl
            if is_pure_adult:
                _pure_adult_keys.add(str(s.get("key", "")))
                _adult_blocked_records.append(s)
                cache.pop(api, None)  # 清掉色情缓存，防止回退
                continue
            # XML(type=0) 无分类且无历史缓存/声明分类 -> 剔除
            if s.get("type") == 0 and not declared_names:
                print(f"[cms-nocat] 剔除无分类 XML 源: {s.get('name')} ({api})")
                _dead_http_keys.add(str(s.get("key", "")))
                cache.pop(api, None)
                continue
            # 接口故障/无分类：仅回退 72h 内且通过白名单校验的缓存
            cache_fresh = False
            if isinstance(entry, dict) and entry.get("at"):
                try:
                    from datetime import datetime as _cdt, timezone as _ctz
                    _at_dt = _cdt.fromisoformat(str(entry["at"]).replace("Z", "+00:00"))
                    if _at_dt.tzinfo is None:
                        _at_dt = _at_dt.replace(tzinfo=_ctz.utc)
                    _now_dt = _cdt.fromisoformat(str(_now_iso).replace("Z", "+00:00"))
                    if _now_dt.tzinfo is None:
                        _now_dt = _now_dt.replace(tzinfo=_ctz.utc)
                    cache_fresh = (_now_dt - _at_dt).total_seconds() <= 72 * 3600
                except Exception:
                    cache_fresh = False
            fallback_cats = (
                list(entry.get("cats") or [])
                if (isinstance(entry, dict) and cache_fresh)
                else []
            )
            if fallback_cats:
                allowed_set = _MUSIC_CATS if is_music else _ALLOWED_OUT_CATS
                fallback_cats = [c for c in fallback_cats if str(c).strip() in allowed_set]
                bad_fb, _ = _is_adult_cat_list(fallback_cats, is_music_exempt=is_music) if fallback_cats else (True, "empty")
                if not bad_fb and fallback_cats:
                    s["categories"] = fallback_cats
                    s["category_provenance"] = "cache"
                else:
                    cache.pop(api, None)
                    _pure_adult_keys.add(str(s.get("key", "")))
                    _adult_blocked_records.append(s)
    # 整源剔除实测 403/404/410/5xx 死站
    if _dead_http_keys:
        before = len(vod_sites)
        vod_sites = [s for s in vod_sites if str(s.get("key", "")) not in _dead_http_keys]
        print(f"[cms-dead] 剔除 {before - len(vod_sites)} 个死站: {sorted(_dead_http_keys)}")
    # 整源剔除纯色情站（名字干净但分类/片名为成人内容）
    if _pure_adult_keys:
        before = len(vod_sites)
        vod_sites = [s for s in vod_sites if str(s.get("key", "")) not in _pure_adult_keys]
        print(f"[adult-filter] 剔除 {before - len(vod_sites)} 个纯色情/野生分类源: {sorted(_pure_adult_keys)}")
    # 名字级成人过滤：兜住走 DRPy 本地兜底分类(未被分类占比命中)的名字级成人站
    _before_name_adult = list(vod_sites)
    vod_sites, _name_dropped = _gs._filter_adult_sites(vod_sites, _adult_tokens)
    if _name_dropped:
        _kept_ids2 = {id(x) for x in vod_sites}
        _adult_blocked_records.extend(x for x in _before_name_adult if id(x) not in _kept_ids2)
        print(f"[adult-filter] 名字级剔除 {len(_name_dropped)} 个成人源: {_name_dropped}")
    _denied_n = _persist_adult_denylist(con, _adult_blocked_records, _now_iso)
    if _denied_n:
        print(f"[adult-filter] 自动永久拉黑写入 list_state=deny: {_denied_n} 条指纹")
    _save_cache(cache)
    # 站点级分类覆盖（config/site-category-overrides.json）：官源等无法 ac=list 检测的源补少儿等分类
    _override_n = apply_site_category_overrides(vod_sites)
    if _override_n:
        print(f"[category-override] 应用站点分类覆盖: {_override_n} 个")
    _official_n = ensure_official_platform_categories(vod_sites)
    if _official_n:
        print(f"[category-override] 官源纪录片/少儿兜底: {_official_n} 个")
    vod_sites = _apply_category_quota(vod_sites)[: args.limit]

    # 3. 组装：顶层结构沿用模板（spider/lives/parses/hosts/flags/doh/rules/ads/wallpaper）
    #    发布前再次归一化 type 并兜底剔除任何黑名单/本机回环地址
    final_sites = []
    for _s in tool_sites + vod_sites:
        _api = str(_s.get("api", "") or "")
        if (
            _is_blocked_host(_api)
            or (_is_loopback_api(_api) and not _is_allowed_local_drpys(_s, drpys_dir))
            or _is_blocked_api(_api)
        ):
            continue
        _normalize_site_type(_s)
        if _s.get("type") in (0, 1):
            _cats = _s.get("categories")
            if not isinstance(_cats, list) or not [c for c in _cats if str(c).strip()]:
                print(f"[cms-nocat-gate] 剔除无分类 type={_s.get('type')} 源: {_s.get('name')} ({_s.get('key')})")
                continue
        if _s.get("type") in (0, 1) and _s.get("searchable") is None:
            _s["searchable"] = 1
        final_sites.append(_s)
    result = dict(template)
    synced_md5 = _sync_spider_jar_md5(result, sm_root)
    if synced_md5:
        print(f"[spider-md5] 同步真实 MD5: {synced_md5}")
    if not args.no_self_host_jars:
        jar_stats = _self_host_custom_jars(final_sites, sm_root, con, spider_classes=spider_classes)
        print(f"[self-host-jars] {jar_stats}")
    result["sites"] = final_sites
    result["parses"] = _clean_parses(list(template.get("parses", [])))
    result["lives"] = _filter_lives(list(template.get("lives", [])))

    # 注入直播源：聚合 M3U 优先（新目录优先，兼容旧目录），其次 live-report.json 的 official_url
    agg_candidates = [
        Path(args.output).parent / "aggregated-live.m3u",
        sm_root / "subscription" / "aggregated-live.m3u",
        Path("/opt/ponyo-source-manager/subscription/aggregated-live.m3u"),
        Path("/opt/ponyo-source-manager/src/subscription/aggregated-live.m3u"),
    ]
    agg_m3u = next((c for c in agg_candidates if c.is_file() and c.stat().st_size > 100), agg_candidates[1])
    agg_cdn_url = "https://api.ponyo.fun/aggregated-live.m3u"
    live_report_path = Path(args.db).resolve().parent.parent / "reports" / "live-report.json"
    if not live_report_path.exists():
        live_report_path = Path("/opt/ponyo-source-manager/reports/live-report.json")

    MIGU_LIVE_ENTRY = {
        "name": "咪咕直播",
        "type": 0,
        "url": "https://develop202.github.io/migu_video/interface.txt",
        "playerType": 2,
        "ua": "okhttp/3.8.1",
        "timeout": 20,
        "epg": "https://api.ponyo.fun/epg",
    }
    injected_live = False
    existing_lives = _filter_lives(list(template.get("lives", [])))
    migu_healthy = _probe_live_url_has_channels(MIGU_LIVE_ENTRY["url"], timeout=6, min_channels=5)
    if not migu_healthy:
        print("[live-check] 咪咕直播为空或不可达，跳过注入并置顶聚合直播")
    # 优先：咪咕直播健康时置顶，否则直接置顶聚合直播
    if agg_m3u.exists() and agg_m3u.stat().st_size > 100:
        live_entry = {
            "name": "聚合直播",
            "type": 0,
            "url": agg_cdn_url,
            "playerType": 1,
            "epg": "https://api.ponyo.fun/epg",
        }
        primary_urls = {MIGU_LIVE_ENTRY["url"], agg_cdn_url}
        head_lives = [MIGU_LIVE_ENTRY, live_entry] if migu_healthy else [live_entry]
        result["lives"] = head_lives + [
            l for l in existing_lives if l.get("url") not in primary_urls
        ]
        injected_live = True
        print(f"Live: injected {'migu + ' if migu_healthy else ''}aggregated m3u ({agg_m3u.stat().st_size}B)")

    # 兜底：live-report.json 的 official_url
    if not injected_live and live_report_path.exists():
        try:
            live_report = json.loads(live_report_path.read_text(encoding="utf-8"))
            summary = live_report.get("summary", {})
            if official_url := summary.get("official_url"):
                official_name = summary.get("official_source") or "四川电信IPTV"
                live_entry = {
                    "name": official_name,
                    "type": 0,
                    "url": official_url,
                    "playerType": 1,
                    "epg": "https://api.ponyo.fun/epg",
                }
                primary_urls = {MIGU_LIVE_ENTRY["url"], official_url}
                head_lives = [MIGU_LIVE_ENTRY, live_entry] if migu_healthy else [live_entry]
                result["lives"] = head_lives + [
                    l for l in existing_lives if l.get("url") not in primary_urls
                ]
        except Exception as e:
            print(f"Warning: failed to inject live source: {e}")
    elif not injected_live:
        head_lives = [MIGU_LIVE_ENTRY] if migu_healthy else []
        result["lives"] = head_lives + [
            l for l in existing_lives if l.get("url") != MIGU_LIVE_ENTRY["url"]
        ]

    # 儿童聚合源（方向1）：ready 时把「儿童动画」站点并入主订阅，并输出 ponyo-children.json
    os.environ.setdefault("CHILDREN_API_URL", "https://api.ponyo.fun")
    try:
        from ponyo_source_manager.publishing import children_aggregate as _children_agg
        _children_res = _children_agg.aggregate_children_sources(args.db)
        _children_site = _children_res.get("tvbox_site")
        if _children_site:
            # 静态分类兜底：App 预读站点时即可识别为少儿频道
            _children_site.setdefault("categories", ["少儿"])
            # 儿童站插到工具源之后(索引=len(tool_sites))，避免沉到列表末尾
            _insert_at = len(tool_sites)
            result["sites"] = (result["sites"][:_insert_at]
                               + [_children_site]
                               + result["sites"][_insert_at:])
            _children_config = dict(template)
            _children_config["sites"] = [_children_site]
            _children_config["lives"] = []
            _children_out = Path(args.output).parent / "ponyo-children.json"
            _children_out.write_text(
                json.dumps(_children_config, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
            print(
                "[children] 儿童聚合源 ready，已并入订阅: "
                + str(_children_res.get("primary_names"))
            )
        else:
            print(
                "[children] 儿童聚合源未 ready（主力 %d）: %s"
                % (_children_res.get("primary", 0), _children_res.get("primary_names"))
            )
    except Exception as _e:
        print(f"[children] 儿童聚合失败（不影响主订阅）: {_e}")

    Path(args.output).parent.mkdir(parents=True, exist_ok=True)
    Path(args.output).write_text(
        json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8"
    )

    print(
        json.dumps(
            {
                "tool_sites": len(tool_sites),
                "vod_sites": len(vod_sites),
                "total_sites": len(result["sites"]),
                "vod_names": [s.get("name", "") for s in vod_sites],
                "output": args.output,
            },
            ensure_ascii=False,
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
