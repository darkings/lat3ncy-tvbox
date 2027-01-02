#!/usr/bin/env python3
"""聚合直播源构建器：全量测速 + 分辨率优选 + verified/candidate 双态 + 生成自有 m3u。

流程：
1. 从 live_candidates.json 的 enabled 源收集全部频道线路
2. 按归一化频道名聚合多源线路
3. 目标频道逐线路测速：
   - 服务器可达 -> verified（带延迟 + 分辨率）
   - 服务器 403/超时但 URL 可信 -> candidate（客户端兜底）
4. 排序：verified高清 > verified标清 > candidate高清 > candidate标清，同级按延迟
5. 生成 subscription/aggregated-live.m3u，写报告
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import re
import shutil
import subprocess
import threading
import time
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import urlparse

from ponyo_source_manager.core import net
from ponyo_source_manager.core.common import CODE_DIR, CONFIG_DIR, DATA_DIR, PONYO_ROOT, REPORT_DIR
from ponyo_source_manager.probes import playback
from ponyo_source_manager.probes.live import (
    _classify_live_source,
    _normalize_channel_name,
    load_configured_live_candidates,
)
from ponyo_source_manager.probes.live_registry import DEFAULT_REGISTRY_DB, LiveRegistry

# 默认聚合目标频道（归一化后的名字，覆盖央视 17 台 + 主流省级卫视 + 少儿/体育/纪实/凤凰/新闻/电影/教育）
DEFAULT_CHANNELS = [
    "CCTV1", "CCTV2", "CCTV3", "CCTV4", "CCTV5", "CCTV5P", "CCTV6", "CCTV7",
    "CCTV8", "CCTV9", "CCTV10", "CCTV11", "CCTV12", "CCTV13", "CCTV14",
    "CCTV15", "CCTV16", "CCTV17",
    "湖南卫视", "浙江卫视", "江苏卫视", "东方卫视", "北京卫视", "广东卫视",
    "深圳卫视", "安徽卫视", "四川卫视", "湖北卫视", "山东卫视", "天津卫视",
    "重庆卫视", "辽宁卫视", "黑龙江卫视", "吉林卫视", "云南卫视", "贵州卫视",
    "广西卫视", "海南卫视", "河北卫视", "河南卫视", "山西卫视", "陕西卫视",
    "甘肃卫视", "东南卫视", "江西卫视", "凤凰卫视",
    # 少儿
    "金鹰卡通", "卡酷少儿", "哈哈炫动", "优漫卡通", "嘉佳卡通", "嘉佳卡通卫视",
    # 体育
    "五星体育", "广东体育", "山东体育", "劲爆体育", "天元围棋",
    # 纪实
    "上海纪实", "上海纪实人文", "纪实人文", "金鹰纪实", "北京纪实",
    "北京纪实科教", "重庆纪实",
    # 凤凰系（凤凰卫视已在上方卫视组）
    "凤凰中文", "凤凰资讯", "凤凰香港",
    # 新闻/都市
    "广东新闻", "四川新闻", "深圳都市", "上海都市",
    # 电影（CHC 付费频道，公开源少，有则收）
    "CHC家庭影院", "CHC动作电影", "CHC高清电影",
    # 教育
    "CETV1", "CETV01", "CETV4", "CETV04",
]

LOGO_NAME = {}
for _i in range(1, 18):
    LOGO_NAME[f"CCTV{_i}"] = f"cctv{_i}"
LOGO_NAME["CCTV5P"] = "cctv5p"

# 收录策略（无永久黑名单，全由测速裁决）：
# - 本轮有实测可播(verified/sniffed)线路 -> 收录
# - 本轮无实测线路但上轮已收录且仍有候选线路 -> 保留（测速波动，避免频道抖动消失）
# - 从未实测通过、仅候选/推测的频道 -> 不收录（播放不了不添加）

RES_TIER = {"4K": 4000, "1080": 3000, "720": 2000, "576": 1000, "SD": 500}

PRIVATE_HOST_RE = re.compile(
    r"https?://(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\."
    r"|169\.254\.|222\.214\.)"
)
IPV6_HOST_RE = re.compile(r"https?://\[[0-9a-fA-F:]+\]")

# 可信域名白名单：服务器 403 不直接丢弃，标记为 candidate
TRUSTED_HOSTS = {
    # CCTV 官方/央视频
    "liveop.cctv.cn",
    "mobilelive-ds.ysp.cctv.cn",
    "hlspull.ysp.cctv.cn",
    # 中国移动视频
    "cmvideo.cn",
    # 湖南卫视公开流
    "liveplay-srs.voc.com.cn",
    # 中国大陆运营商 CDN（服务器境外不可达，客户端可播）
    "39.134.115.163",     # 中国移动 IPTV
    "39.134.24.166",      # 中国移动 IPTV
    "39.134.39.37",       # 中国移动 IPTV
    "125.210.152.18",     # 中国联通 IPTV
    "183.207.248.71",     # 中国移动贵州
    # 云平台直播
    "yunshicloud.com",    # 云南卫视
    "hwapi.yunshicloud.com",
    # 百视通 CDN（东方卫视等官方源）
    "bestv.cn",
    "bp-resource-dfl.bestv.cn",
    # 稳定官方国内 CDN（与 OFFICIAL_CDN_HOSTS 合并）
    "fengshows.cn",
    "hebtv.com",
    "hljtv.com",
    "cctv.cn",
    "voc.com.cn",
    # 大陆个人/自建转发（少儿/体育/新闻/CHC 频道线路，境外服务器不可达，客户端可播）
    "itv.iptv1688.top",
    "tvbox6.icu",
    "wouu.net",
    "119.32.12.17",
    "122.228.73.138",
    "58.19.38.162",
    "111.22.153.159",
}

# 明确屏蔽的直播域名/IP：校园内网、Android 11 Conscrypt 握手失败节点、海外慢节点与死节点
BLOCKED_LIVE_HOSTS = (
    "edu.cn",
    "zby.130519.xyz",
    "74.91.26.218",
    "69.30.245.50",
    "antik.sk",
    "ottiptv.cc",
    "xykt-fix.github.io",
    "go.bkpcp.top",
    "061899.xyz",
    "148.135.93.213",
    "kwimgs.com",
    "cdn-redge.media",
)

STATIC_VOD_EXTS = (".mp4", ".mkv", ".avi", ".mov", ".webm", ".wmv")


def _is_static_vod_url(url: str) -> bool:
    """判断 URL 是否指向静态视频文件（点播而非直播）。"""
    try:
        path = (urlparse(str(url or "")).path or "").lower()
    except Exception:
        return False
    return path.endswith(STATIC_VOD_EXTS)


def _is_stale_or_vod_playlist(playlist_text: str, max_age_days: int = 7) -> bool:
    """识别伪装成直播的点播清单(#EXT-X-ENDLIST)或冻结陈旧直播流(EXT-X-PROGRAM-DATE-TIME 过期)。"""
    if not playlist_text:
        return False
    if "#EXT-X-ENDLIST" in playlist_text:
        return True
    cutoff = datetime.now(timezone.utc) - timedelta(days=max(1, max_age_days))
    for m in re.finditer(r"#EXT-X-PROGRAM-DATE-TIME:([^\r\n]+)", playlist_text):
        raw = m.group(1).strip()
        if raw.endswith("Z"):
            raw = raw[:-1] + "+00:00"
        elif re.search(r"[+-]\d{4}$", raw):
            raw = raw[:-2] + ":" + raw[-2:]
        try:
            dt = datetime.fromisoformat(raw)
        except ValueError:
            continue
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        if dt.astimezone(timezone.utc) < cutoff:
            return True
    return False


def _is_blocked_live_host(url: str) -> bool:
    """判断直播流 URL 是否命中屏蔽域名/IP 黑名单。"""
    try:
        host = (urlparse(str(url or "")).hostname or "").lower().strip(".")
    except Exception:
        return False
    if not host:
        return False
    return any(host == b or host.endswith("." + b) for b in BLOCKED_LIVE_HOSTS)

# 内置补充源：live_candidates.json 之外的公开直播列表
EXTRA_SOURCES = [
    {
        "key": "iptv_org_cn",
        "name": "IPTV-Org China",
        "url": "https://iptv-org.github.io/iptv/countries/cn.m3u",
    },
    {
        "key": "iptv_org_zho",
        "name": "IPTV-Org Chinese",
        "url": "https://iptv-org.github.io/iptv/languages/zho.m3u",
    },
    {
        "key": "suxuang_ipv4",
        "name": "suxuang IPv4",
        "url": "https://cdn.jsdelivr.net/gh/suxuang/myIPTV@main/ipv4.m3u",
    },
    {
        "key": "zhoujie_ipv4",
        "name": "zhoujie IPv4",
        "url": "https://live.zhoujie218.top/tv/iptv4.m3u",
    },
    {
        "key": "aptv_ipv4",
        "name": "APTV IPv4",
        "url": "https://cdn.jsdelivr.net/gh/Kimentanm/aptv@master/m3u/iptv.m3u",
    },
    {
        "key": "guovin_iptv_api",
        "name": "Guovin IPTV API",
        "url": "https://gh-proxy.com/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/result.m3u",
    },
    {
        "key": "vbskycn_iptv4",
        "name": "vbskycn IPv4",
        "url": "https://gh-proxy.com/https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.m3u",
    },
    {
        "key": "guovin_ipv4",
        "name": "Guovin IPv4",
        "url": "https://gh-proxy.com/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u",
    },
    {
        "key": "peterh_cntv4",
        "name": "peterhchina CNTV IPv4",
        "url": "https://gh-proxy.com/https://raw.githubusercontent.com/peterhchina/iptv/main/CNTV-V4.m3u",
    },
    {
        "key": "ibert_o_cn",
        "name": "iBert CN",
        "url": "https://m3u.ibert.me/txt/o_cn.txt",
    },
]



def group_of(norm: str) -> str:
    # 顺序敏感：先匹配更具体的分组，再回落央视/卫视
    if any(m in norm for m in ("卡通", "少儿", "炫动")):
        return "少儿"
    if "纪实" in norm:
        return "纪实"
    if "体育" in norm or norm == "天元围棋":
        return "体育"
    if norm.startswith("CHC"):
        return "电影"
    if "新闻" in norm or norm.endswith("都市"):
        return "新闻"
    if norm.startswith("CETV"):
        return "教育"
    if norm.startswith("凤凰"):
        return "卫视" if norm.endswith("卫视") else "凤凰"
    if norm.startswith(("CCTV", "CGTN")):
        return "央视"
    if norm in ("翡翠台", "明珠台", "TVB翡翠台", "TVB明珠台"):
        return "港澳"
    if norm.endswith("卫视") or norm in ("凤凰卫视", "星空卫视"):
        return "卫视"
    return "其他"


def _now() -> str:
    return datetime.now(timezone.utc).isoformat()


def fetch_source_content(url: str) -> str | None:
    fallbacks = [url]
    m = re.match(r"https://cdn\.jsdelivr\.net/gh/([^@]+)@([^/]+)/(.+)", url)
    if m:
        repo, branch, path = m.groups()
        fallbacks += [
            f"https://gh-proxy.com/https://raw.githubusercontent.com/{repo}/{branch}/{path}",
            f"https://raw.githubusercontent.com/{repo}/{branch}/{path}",
        ]
    for u in fallbacks:
        try:
            content = net.fetch_text(u, timeout=8, limiter=None)
            if content and len(content) > 200:
                return content
        except Exception:
            continue
    return None


def parse_entries(content: str) -> list[tuple[str, str, str]]:
    """解析 M3U/TXT -> [(频道名, URL, EXTINF行原文)]，保留分辨率标记。"""
    entries: list[tuple[str, str, str]] = []
    lines = content.splitlines()
    if content.strip().startswith("#EXTM3U"):
        current_name = None
        current_extinf = ""
        for line in lines:
            line = line.strip()
            if line.startswith("#EXTINF"):
                current_extinf = line
                current_name = line.split(",")[-1].strip()
            elif line.startswith(("http://", "https://")) and current_name:
                entries.append((current_name, line, current_extinf))
            elif line.startswith("#"):
                continue
            elif not line:
                continue
    else:
        for line in lines:
            line = line.strip()
            if not line or line.startswith("#") or ",http" not in line:
                continue
            name, _, url = line.partition(",")
            name, url = name.strip(), url.strip()
            if name and url.startswith(("http://", "https://")):
                entries.append((name, url, line))
    return entries


VOD_PROXY = [
    "https://gh.927223.xyz/", "https://ghfast.top/", "https://gh-proxy.com/",
    "https://github.moeyy.xyz/", "https://ghproxy.net/", "https://mirror.ghproxy.com/",
    "https://raw.kkgithub.com/", "https://down.nigx.cn/", "https://fastgit.cc/",
    "https://gh-proxy.org/", "https://cdn.gh-proxy.org/", "https://gh.tryxd.cn/",
    "https://raw.gitmirror.com/", "https://ghproxy.com/", "https://gh.halonice.com/",
]


def _real_url(u: str) -> str:
    for p in VOD_PROXY:
        if u.startswith(p):
            return u[len(p):]
    return u


def load_vod_sources(path: str, min_china: int = 30) -> list[dict]:
    """从点播挖掘的筛查报告(lives-screened.json)读取有效直播源。

    按真实源URL去重(去掉代理镜像重复)，只保留中国频道数 >= min_china 的。
    返回 collect_routes 可用的 [{key,name,url}] 列表。
    """
    fp = Path(path)
    if not fp.exists():
        print(f"[vod] 挖掘报告不存在: {path}, 跳过")
        return []
    data = json.loads(fp.read_text(encoding="utf-8"))
    entries = data.get("valid_entries", [])
    best: dict[str, dict] = {}
    for r in entries:
        if r.get("china_channels", 0) < min_china:
            continue
        ru = _real_url(str(r.get("url", "")))
        if ru not in best or r.get("china_channels", 0) > best[ru].get("china_channels", 0):
            best[ru] = r
    import hashlib
    out = []
    for r in best.values():
        raw_url = str(r.get("url", "") or "")
        ru = _real_url(raw_url)
        digest = hashlib.sha1(ru.encode("utf-8", errors="ignore")).hexdigest()[:10]
        key = f"vod_{digest}"
        out.append({
            "key": key,
            "name": str(r.get("name", key)),
            # 用原始(可能是CDN镜像)URL, 保证国内服务器可达
            "url": raw_url,
        })
    print(f"[vod] 从挖掘报告载入 {len(out)} 个新源(中国频道>={min_china})")
    return out


def collect_routes(
    sources: list[dict],
    target_set: set[str] | None = None,
    registry: LiveRegistry | None = None,
    min_target_routes: int = 5,
    max_fetch_fails: int = 3,
) -> dict[str, list[tuple[str, str, str]]]:
    """汇总所有源线路：{归一化频道名: [(url, 源key, extinf原文)]}。

    传入 target_set 时只解析/收集目标频道，跳过其余无关频道以节省算力。
    传入 registry 时回写每个上游源的抓取健康度，实现空壳/死源自动冷却淘汰。
    """
    pool: dict[str, list[tuple[str, str, str]]] = {}
    stats = []
    contents: dict[int, str | None] = {}
    if len(sources) > 1:
        max_w = min(12, len(sources))
        with concurrent.futures.ThreadPoolExecutor(max_workers=max_w) as ex:
            fut_map = {ex.submit(fetch_source_content, str(s.get("url", ""))): i for i, s in enumerate(sources)}
            for fut in concurrent.futures.as_completed(fut_map):
                idx = fut_map[fut]
                try:
                    contents[idx] = fut.result()
                except Exception:
                    contents[idx] = None
    else:
        for i, s in enumerate(sources):
            contents[i] = fetch_source_content(str(s.get("url", "")))

    for idx, src in enumerate(sources):
        key = src.get("key", "?")
        url = str(src.get("url", ""))
        canonical = src.get("canonical_url") or _real_url(url)
        content = contents.get(idx)
        if not content:
            if registry is not None:
                registry.record_fetch_result(
                    canonical, ok=False, target_routes_found=0,
                    min_target_routes=min_target_routes, max_fetch_fails=max_fetch_fails,
                )
            stats.append((key, "fetch_failed", 0))
            continue
        reject = _classify_live_source(str(src.get("name", key)), url, content)
        if reject in ("ipv6_only", "carousel_rooms", "fetch_failed"):
            if registry is not None:
                registry.record_fetch_result(
                    canonical, ok=False, target_routes_found=0,
                    min_target_routes=min_target_routes, max_fetch_fails=max_fetch_fails,
                )
            stats.append((key, f"skipped:{reject}", 0))
            continue
        n = 0
        for name, entry_url, extinf in parse_entries(content):
            if (
                IPV6_HOST_RE.search(entry_url)
                or PRIVATE_HOST_RE.search(entry_url)
                or _is_blocked_live_host(entry_url)
                or _is_static_vod_url(entry_url)
            ):
                continue
            norm = _normalize_channel_name(name)
            if not norm:
                continue
            if target_set is not None and norm not in target_set:
                continue
            pool.setdefault(norm, []).append((entry_url, key, extinf))
            n += 1
        if registry is not None:
            registry.record_fetch_result(
                canonical, ok=True, target_routes_found=n,
                min_target_routes=min_target_routes, max_fetch_fails=max_fetch_fails,
            )
        stats.append((key, "ok", n))
    for key, status, n in stats:
        print(f"  源 {key}: {status}, 收录线路 {n}")
    return pool


def res_from_text(text: str) -> int | None:
    """从任意文本（EXTINF/URL/频道名）推断分辨率档。"""
    text = text.lower()
    if re.search(r"4k|uhd|2160p", text):
        return RES_TIER["4K"]
    if re.search(r"1080p|fhd|全高清", text):
        return RES_TIER["1080"]
    if re.search(r"720p|\bhd\b", text):
        return RES_TIER["720"]
    if re.search(r"576[ip]|\bsd\b|标清", text):
        return RES_TIER["576"]
    return None


def parse_m3u8_resolution(playlist_text: str) -> int | None:
    """解析 M3U8 master playlist 的 RESOLUTION=WxH，取最高档。"""
    best: int | None = None
    for m in re.finditer(r"RESOLUTION=\d+x(\d+)", playlist_text):
        height = int(m.group(1))
        if height >= 2000:
            tier = RES_TIER["4K"]
        elif height >= 1000:
            tier = RES_TIER["1080"]
        elif height >= 700:
            tier = RES_TIER["720"]
        else:
            tier = RES_TIER["576"]
        if best is None or tier > best:
            best = tier
    return best


_GENERIC_TS_PREFIXES = frozenset({
    "segment", "seg", "chunk", "index", "live", "media",
    "stream", "playlist", "video", "ts", "hls", "part", "frag",
})
_NUMERIC_OR_TS_PREFIX_RE = re.compile(r"^[\d_-]+$")


def _is_generic_ts_prefix(norm_prefix: str) -> bool:
    if not norm_prefix or norm_prefix in _GENERIC_TS_PREFIXES:
        return True
    if len(norm_prefix) <= 2:
        return True
    if _NUMERIC_OR_TS_PREFIX_RE.fullmatch(norm_prefix):
        return True
    # Date/epoch timestamp prefixes (e.g. 20251201225425-01) collide across distinct channels
    if re.search(r"\d{8,}", norm_prefix):
        return True
    return False


def content_fingerprint(playlist_text: str, base_url: str = "") -> str:
    """从 m3u8 播放列表提取内容指纹，用于识别"同源中转串台"。

    优先取腾讯云 txspiseq（同一后端流该值相同）；
    否则取首个 ts 分片前缀；遇到 segment/index/chunk 或纯数字/时间戳等通用前缀时
    保留父目录（或基于 base_url 解析 host+目录），避免把不同频道同分钟切片
    误判为同一频道而跨台误杀。
    """
    if not playlist_text:
        return ""
    m = re.search(r"txspiseq=(\d+)", playlist_text)
    if m:
        return "txs:" + m.group(1)
    for line in playlist_text.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        raw_path = line.split("?", 1)[0].strip()
        parts = [p for p in raw_path.split("/") if p]
        if not parts:
            continue
        seg = parts[-1]
        if not seg.endswith(".ts"):
            continue
        parent = parts[-2] if len(parts) >= 2 else ""
        m2 = re.match(r"([A-Za-z0-9_-]*?)[-.]?\d+\.ts$", seg)
        prefix = m2.group(1) if m2 else ""
        norm_prefix = prefix.lower().rstrip("_-")
        is_abs = raw_path.startswith(("http://", "https://"))
        is_generic = _is_generic_ts_prefix(norm_prefix)
        if not is_generic:
            if parent and not is_abs:
                return f"ts:{parent}/{prefix}"
            return f"ts:{prefix}"
        if parent and not is_abs:
            return f"ts:{parent}/{norm_prefix or 'num'}"
        if base_url:
            from urllib.parse import urljoin

            full = urljoin(base_url, raw_path)
            parsed = urlparse(full)
            if parsed.hostname:
                dir_path = (parsed.path or "").rsplit("/", 1)[0]
                if dir_path:
                    return f"ts:{parsed.hostname.lower()}{dir_path}/{norm_prefix or 'num'}"
        return ""
    return ""


# 稳定官方国内 CDN 域名白名单：优先作为首台和首选线路
# 注意：移除 zohi.tv（福州地方台域名），避免错排抢占甘肃卫视等外省台首选
OFFICIAL_CDN_HOSTS = (
    "bestv.cn",
    "hebtv.com",
    "hljtv.com",
    "cctv.cn",
    "voc.com.cn",
    "yunshicloud.com",
    "fengshows.cn",
)


def _canonical_live_url(url: str) -> str:
    """规范化直播 URL 用于跨频道去重（忽略 http/https 协议差异与默认端口）。"""
    raw = str(url or "").strip()
    if not raw:
        return ""
    try:
        p = urlparse(raw)
        host = (p.hostname or "").lower().strip(".")
        if not host:
            return raw.lower()
        port = p.port
        if (p.scheme.lower() == "http" and port == 80) or (p.scheme.lower() == "https" and port == 443):
            port = None
        netloc = f"{host}:{port}" if port else host
        path = p.path or ""
        query = f"?{p.query}" if p.query else ""
        return f"{netloc}{path}{query}"
    except Exception:
        return raw.lower()


_CHANNEL_URL_MISMATCH_RULES: dict[str, tuple[str, ...]] = {
    "陕西卫视": ("g_shanxi", "sxrtv", "shanxi"),
    "山西卫视": ("g_shaanxi", "snrtv", "shaanxi"),
}


def _is_mismatched_channel_url(channel: str, url: str) -> bool:
    """拦截明显的跨省台 URL 错配（如福州台 fztv- 挂到外省台、山西台挂到陕西卫视）。"""
    ch = str(channel or "").strip()
    low = str(url or "").lower()
    if not ch or not low:
        return False
    if "fztv-" in low and "福州" not in ch:
        return True
    bad_tokens = _CHANNEL_URL_MISMATCH_RULES.get(ch)
    if bad_tokens and any(tok in low for tok in bad_tokens):
        return True
    return False

_IPV4_HOST_RE = re.compile(r"\d{1,3}(?:\.\d{1,3}){3}")


def is_official_cdn(url: str) -> bool:
    """判断直播 URL 主机是否属于稳定官方国内 CDN。"""
    try:
        host = (urlparse(str(url or "")).hostname or "").lower().strip(".")
    except Exception:
        return False
    if not host:
        return False
    return any(host == d or host.endswith("." + d) for d in OFFICIAL_CDN_HOSTS)


def _is_raw_ip_or_relay_stream(url: str) -> bool:
    """识别裸 IP 或常见 IPTV 中转端口/路径流（易抖动，需二次连续探测防抖）。"""
    raw = str(url or "")
    try:
        parsed = urlparse(raw)
        host = (parsed.hostname or "").lower()
        port = parsed.port
    except Exception:
        return False
    if _IPV4_HOST_RE.fullmatch(host):
        return True
    if port in (9901, 35455, 9977):
        return True
    if "/tsfile/live/" in raw or "key=txiptv" in raw:
        return True
    return False


def is_trusted_host(url: str) -> bool:
    """URL 的主机（域名或IP）是否在可信白名单中（屏蔽域名优先拒绝）。"""
    if _is_blocked_live_host(url):
        return False
    try:
        host = urlparse(url).hostname or ""
        # 直接匹配 IP，或域名后缀匹配
        return host in TRUSTED_HOSTS or any(host.endswith(d) for d in TRUSTED_HOSTS if "." in d)
    except Exception:
        return False


def is_relay_select_url(url: str) -> bool:
    """识别"参数选台"中转代理：路径以 .php/.asp/.jsp 等动态脚本结尾且带 id= 参数。

    这类入口(如 tl.php?id=cctv8)由后端按 id 转发真实流, 但后端常丢失 id 参数,
    导致所有台返回同一频道内容。服务器端又常 403 拿不到 m3u8 做内容指纹,
    因此按 URL 形态直接识别并降权, 永不作为首选。
    """
    try:
        p = urlparse(url)
        path = (p.path or "").lower()
        query = (p.query or "").lower()
        if re.search(r"\.(php|asp|aspx|jsp|do|action)$", path) and re.search(r"(^|&)id=", query):
            return True
    except Exception:
        pass
    return False


class HostFailTracker:
    """In-memory per-run circuit breaker for hosts failing repeatedly."""

    def __init__(self, threshold: int = 6):
        self.threshold = max(1, int(threshold))
        self._lock = threading.Lock()
        self._consecutive_fails: dict[str, int] = {}

    @staticmethod
    def _host_of(url: str) -> str:
        try:
            return (urlparse(str(url or "")).hostname or "").lower()
        except Exception:
            return ""

    def should_skip(self, url: str) -> bool:
        host = self._host_of(url)
        if not host:
            return False
        with self._lock:
            return self._consecutive_fails.get(host, 0) >= self.threshold

    def record(self, url: str, ok: bool) -> None:
        host = self._host_of(url)
        if not host:
            return
        with self._lock:
            if ok:
                self._consecutive_fails[host] = 0
            else:
                self._consecutive_fails[host] = self._consecutive_fails.get(host, 0) + 1


def _is_audio_only_live_url(url: str) -> bool:
    """识别明显为纯音频/广播电台的直播 URL（避免误入电视频道）。"""
    low = str(url or "").lower()
    if "/audio/" in low:
        return True
    if "satellitepull.cnr.cn/live/" in low and ("gb/" in low or "gb." in low):
        return True
    return False


def _is_audio_only_playlist(text: str) -> bool:
    """检测纯音频 HLS 清单（无视频编解码器或仅 mp4a）。"""
    if not text or "#EXTM3U" not in text:
        return False
    low = text.lower()
    if 'codecs="' in low:
        codec_vals = re.findall(r'codecs="([^"]+)"', low)
        if codec_vals and all(
            ("mp4a" in c or "aac" in c or "mp3" in c)
            and not any(v in c for v in ("avc", "h264", "hevc", "hvc", "hev", "vp9", "av01"))
            for c in codec_vals
        ):
            return True
    return False


import urllib.request as _stdlib_urllib_request

_DEFAULT_URLOPEN = _stdlib_urllib_request.urlopen


def _probe_stream_header(url: str, timeout: int = 5) -> tuple[bool, str]:
    """检测 HTTP 直播响应头和首包字节，拦截伪装成 .php 的静态 MP4 / 纯音频广播 / HTML / 非直播流或对安卓 okhttp 超时/拒访的源。"""
    if not str(url or "").lower().startswith(("http://", "https://")):
        return True, ""
    if _is_audio_only_live_url(url):
        return False, "audio_only_url"
    import urllib.error
    import urllib.request

    use_mocked_urlopen = urllib.request.urlopen is not _DEFAULT_URLOPEN
    if use_mocked_urlopen:
        req = urllib.request.Request(url, headers={"User-Agent": "okhttp/3.15"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                status = int(getattr(resp, "status", 200))
                if status >= 400:
                    return False, f"http_status:{status}"
                ctype = str(resp.headers.get("Content-Type") or "").lower()
                head = resp.read(2048) or b""
        except urllib.error.HTTPError as exc:
            return False, f"okhttp_http_{exc.code}"
        except Exception as exc:
            return False, f"okhttp_probe_failed:{type(exc).__name__}"
    else:
        try:
            safe_url = net.check_public_url(url, timeout=timeout)
        except Exception as exc:
            return False, f"ssrf_blocked:{type(exc).__name__}"
        req = urllib.request.Request(
            safe_url,
            headers={
                "User-Agent": "okhttp/3.15",
            },
        )
        try:
            resp = net._ssrf_opener.open(req, timeout=timeout)
            try:
                status = int(getattr(resp, "status", 200))
                if status >= 400:
                    return False, f"http_status:{status}"
                ctype = str(resp.headers.get("Content-Type") or "").lower()
                head = resp.read(2048) or b""
            finally:
                getattr(resp, "close", lambda: None)()
        except urllib.error.HTTPError as exc:
            return False, f"okhttp_http_{exc.code}"
        except Exception as exc:
            return False, f"okhttp_probe_failed:{type(exc).__name__}"
    if any(bad in ctype for bad in ("video/mp4", "video/quicktime", "audio/")):
        return False, f"disallowed_ctype:{ctype}"
    if b"ftyp" in head[:32]:
        return False, "mp4_ftyp_magic"
    # 允许 HLS (#EXTM3U)、MPEG-TS (0x47 sync byte)、FLV (b"FLV")
    if head.startswith(b"#EXTM3U") or b"#EXTM3U" in head[:128]:
        if _is_audio_only_playlist(head.decode("utf-8", errors="ignore")):
            return False, "audio_only_hls"
        return True, ""
    if head.startswith(b"FLV"):
        return True, ""
    if len(head) >= 189 and head[0] == 0x47 and head[188] == 0x47:
        return True, ""
    if head and "mpegurl" not in ctype and "mpegts" not in ctype and "mp2t" not in ctype and "flv" not in ctype:
        return False, f"not_live_payload:{ctype}"
    return True, ""


_DEFAULT_NET_FETCH_TEXT = net.fetch_text


def _fetch_playlist_with_final_url(url: str, timeout: int = 5) -> tuple[str, str]:
    """Fetch HLS playlist text while preserving post-redirect final_url for relative segments."""
    if net.fetch_text is not _DEFAULT_NET_FETCH_TEXT:
        return (net.fetch_text(url, timeout=timeout, limiter=None) or "", url)
    import urllib.request

    safe_url = net.check_public_url(url, timeout)
    req = urllib.request.Request(safe_url, headers={"User-Agent": "okhttp/3.15"})
    resp = net._ssrf_opener.open(req, timeout=timeout)
    try:
        data = net._read_and_decompress(resp, 2 * 1024 * 1024)
        final_url = str(getattr(resp, "geturl", lambda: url)() or url)
        return data.decode("utf-8", errors="replace"), final_url
    finally:
        getattr(resp, "close", lambda: None)()


def _probe_segment_realtime_ok(
    playlist_url: str,
    playlist_text: str,
    timeout: float = 6.0,
) -> tuple[bool, str]:
    """实测 HLS 直播最新媒体分片下载耗时，拦截“3s 切片需下 17-36s”的慢死卡顿源。"""
    import urllib.parse
    import urllib.request

    text = str(playlist_text or "")
    cur_url = str(playlist_url or "")
    if "#EXTM3U" not in text:
        return True, ""

    # 支持主清单 -> 嵌套子 M3U8（最多展开 2 层）
    for _ in range(2):
        lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
        entries = [ln for ln in lines if not ln.startswith("#")]
        if not entries:
            return True, ""
        if "#EXT-X-STREAM-INF" in text:
            sub_url = urllib.parse.urljoin(cur_url, entries[0])
            try:
                sub_text, final_sub_url = _fetch_playlist_with_final_url(
                    sub_url, timeout=int(min(5, timeout))
                )
            except Exception:
                return False, "sub_playlist_fetch_failed"
            if not sub_text:
                return False, "sub_playlist_empty"
            cur_url = final_sub_url or sub_url
            text = sub_text
            continue
        break

    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    m_td = re.search(r"#EXT-X-TARGETDURATION:(\d+(?:\.\d+)?)", text)
    if not m_td:
        return True, ""
    target_dur = float(m_td.group(1))
    if target_dur <= 0:
        return True, ""

    media_segs = [ln for ln in lines if not ln.startswith("#")]
    if not media_segs:
        return True, ""
    seg_url = urllib.parse.urljoin(cur_url, media_segs[-1])
    if not seg_url.lower().startswith(("http://", "https://")):
        return True, ""

    max_elapsed = target_dur * 0.75
    budget = min(float(timeout), max(1.2, max_elapsed))
    use_mocked_urlopen = urllib.request.urlopen is not _DEFAULT_URLOPEN
    t0 = time.monotonic()
    if use_mocked_urlopen:
        req = urllib.request.Request(seg_url, headers={"User-Agent": "okhttp/3.15"})
        try:
            with urllib.request.urlopen(req, timeout=budget + 0.5) as resp:
                total_bytes = 0
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    total_bytes += len(chunk)
                    if time.monotonic() - t0 > budget:
                        return False, f"segment_too_slow:{time.monotonic() - t0:.2f}s>target{target_dur:.1f}s"
        except Exception as exc:
            return False, f"segment_timeout_or_error:{type(exc).__name__}"
    else:
        try:
            safe_seg_url = net.check_public_url(seg_url, timeout=budget)
        except Exception as exc:
            return False, f"segment_ssrf_blocked:{type(exc).__name__}"
        req = urllib.request.Request(safe_seg_url, headers={"User-Agent": "okhttp/3.15"})
        try:
            resp = net._ssrf_opener.open(req, timeout=budget + 0.5)
            try:
                total_bytes = 0
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    total_bytes += len(chunk)
                    if time.monotonic() - t0 > budget:
                        return False, f"segment_too_slow:{time.monotonic() - t0:.2f}s>target{target_dur:.1f}s"
            finally:
                getattr(resp, "close", lambda: None)()
        except Exception as exc:
            return False, f"segment_timeout_or_error:{type(exc).__name__}"

    elapsed = time.monotonic() - t0
    if elapsed > max_elapsed:
        return False, f"segment_too_slow:{elapsed:.2f}s>target{target_dur:.1f}s"
    if total_bytes <= 0:
        return False, "segment_empty"
    return True, ""


def probe_route(url: str, extinf: str, timeout: int = 8,
                ffprobe_timeout: int = 6,
                max_latency_ms: int = 5000,
                host_tracker: HostFailTracker | None = None,
                stability_sleep: float = 1.0) -> dict | None:
    """测单条线路：verified（服务器可播）或 candidate（403但可信域名）。"""
    if _is_blocked_live_host(url) or _is_static_vod_url(url):
        return None
    if host_tracker is not None and host_tracker.should_skip(url):
        return None
    eff_timeout = max(3.0, float(min(timeout, 6)))
    try:
        res = playback.verify_playback(url, timeout=eff_timeout, retries=1)
    except TypeError:
        res = playback.verify_playback(url)
    latency = int(res.get("latency_ms") or 9999)
    ok = res.get("success") == 1
    if host_tracker is not None:
        host_tracker.record(url, ok)
    if ok and max_latency_ms > 0 and latency > int(max_latency_ms * 1.5):
        return None

    target_url = (res.get("sniffed_url") or res.get("final_url") or url) if ok else url
    tier = None
    playlist_text = ""
    playlist_base_url = target_url
    if ok:
        # 复用 verify_playback() 返回的播放列表文本与首片耗时，避免 4-6 倍重复请求
        playlist_text = str(res.get("playlist_text") or "")
        first_frame_ms = int(res.get("first_frame_ms") or 0)
        if playlist_text:
            if _is_stale_or_vod_playlist(playlist_text):
                return None
            if first_frame_ms <= 0 or first_frame_ms > 3500:
                seg_ok, _seg_reason = _probe_segment_realtime_ok(playlist_base_url, playlist_text, timeout=5.0)
                if not seg_ok:
                    return None
            tier = parse_m3u8_resolution(playlist_text)
        else:
            stream_ok, _reason = _probe_stream_header(target_url, timeout=4)
            if not stream_ok:
                return None
            try:
                playlist_text, playlist_final_url = _fetch_playlist_with_final_url(target_url, timeout=4)
                playlist_base_url = playlist_final_url or target_url
                if playlist_text:
                    if _is_stale_or_vod_playlist(playlist_text):
                        return None
                    if first_frame_ms <= 0 or first_frame_ms > 3500:
                        seg_ok, _seg_reason = _probe_segment_realtime_ok(playlist_base_url, playlist_text, timeout=5.0)
                        if not seg_ok:
                            return None
                    tier = parse_m3u8_resolution(playlist_text)
            except Exception:
                playlist_text = ""

        if tier is None and res.get("m3u8_height"):
            mh = int(res.get("m3u8_height") or 0)
            tier = (
                RES_TIER["4K"] if mh >= 2000 else
                RES_TIER["1080"] if mh >= 1000 else
                RES_TIER["720"] if mh >= 700 else
                RES_TIER["576"] if mh > 0 else None
            )

        # 裸 IP / :9901 中转流二次连续探测防抖，剔除偶发超时节点
        if _is_raw_ip_or_relay_stream(playlist_base_url) and not is_official_cdn(playlist_base_url):
            if stability_sleep > 0:
                time.sleep(stability_sleep)
            stream_ok2, _reason2 = _probe_stream_header(playlist_base_url, timeout=4)
            if not stream_ok2:
                return None
            if "#EXTM3U" in playlist_text:
                try:
                    playlist_text2, playlist_final_url2 = _fetch_playlist_with_final_url(playlist_base_url, timeout=4)
                    playlist_base_url2 = playlist_final_url2 or playlist_base_url
                except Exception:
                    return None
                if not playlist_text2:
                    return None
                seg_ok2, _seg_reason2 = _probe_segment_realtime_ok(playlist_base_url2, playlist_text2, timeout=5.0)
                if not seg_ok2:
                    return None

    if tier is None:
        tier = res_from_text(extinf + " " + url)
    if tier is None and ok:
        tier = ffprobe_resolution(url, ffprobe_timeout)

    if ok:
        # 嗅探型源：入口是网页/跳转，真实流靠 sniff_media_url 提取。
        # 播放器(IJK/Exo)直放入口地址会拿到网页或403，故标 sniffed 单独降权。
        sniffed_url = res.get("sniffed_url") or ""
        status = "sniffed" if sniffed_url else "verified"
        return {
            "url": url,
            "latency_ms": latency,
            "res_tier": tier or RES_TIER["720"],
            "res_label": tier_label(tier),
            "status": status,
            "sniffed_url": sniffed_url,
            "official_cdn": is_official_cdn(target_url),
            "fingerprint": content_fingerprint(playlist_text, playlist_base_url),
        }

    if is_trusted_host(url):
        if max_latency_ms > 0 and latency > max_latency_ms:
            return None
        # 参数选台中转(如 tl.php?id=xxx): 服务器 403 无法校验内容, 且实测存在
        # 后端丢 id 导致所有台同一画面的串台问题, 单独标 relay 排到 candidate 之后。
        relay = is_relay_select_url(url)
        return {
            "url": url,
            "latency_ms": latency,
            "res_tier": tier or RES_TIER["720"],
            "res_label": tier_label(tier),
            "status": "relay" if relay else "candidate",
            "official_cdn": is_official_cdn(url),
            "fingerprint": "",
        }

    return None


def tier_label(tier: int | None) -> str:
    return {4000: "4K", 3000: "1080p", 2000: "720p", 1000: "576p", 500: "SD"}.get(
        tier or 2000, "720p"
    )


def ffprobe_resolution(url: str, timeout: int) -> int | None:
    try:
        safe_url = net.check_public_url(url, timeout=timeout)
    except Exception:
        return None
    try:
        r = subprocess.run(
            [
                "ffprobe", "-v", "error",
                "-protocol_whitelist", "http,https,tcp,tls,crypto",
                "-select_streams", "v:0",
                "-show_entries", "stream=width,height",
                "-of", "csv=p=0",
                safe_url,
            ],
            capture_output=True, text=True, timeout=timeout,
        )
        m = re.search(r"(\d{3,4}),(\d{3,4})", r.stdout or "")
        if not m:
            return None
        height = int(m.group(2))
        if height >= 2000:
            return RES_TIER["4K"]
        if height >= 1000:
            return RES_TIER["1080"]
        if height >= 700:
            return RES_TIER["720"]
        return RES_TIER["576"]
    except (subprocess.TimeoutExpired, OSError, ValueError):
        return None


def sample_routes(
    routes: list[tuple[str, str, str]],
    max_probe: int,
    per_source: int = 6,
) -> list[tuple[str, str, str]]:
    """对一个频道的线路做来源多样化采样。

    routes 按 collect_routes 的顺序是“按源分组”的，若直接取前 N 条，
    会被线路最多的巨型源霸占。这里按来源轮询采样，每个源最多 per_source 条，
    直到凑够 max_probe；不足时再用原始顺序补齐。
    """
    if max_probe <= 0:
        return routes

    by_src: dict[str, list[tuple[str, str]]] = {}
    order: list[str] = []
    for u, k, e in routes:
        if k not in by_src:
            by_src[k] = []
            order.append(k)
        by_src[k].append((u, e))

    # 每个源内部按稳定性优先级排序：官方国内 CDN > 可信域名 > 普通 IP/中转
    for k in order:
        by_src[k].sort(
            key=lambda item: (
                0 if is_official_cdn(item[0]) else (1 if is_trusted_host(item[0]) else 2)
            )
        )

    picked: list[tuple[str, str, str]] = []
    seen: set[tuple[str, str]] = set()

    # 轮询采样：每个源每次取 1 条，共 per_source 轮
    for round_i in range(per_source):
        for k in order:
            if len(picked) >= max_probe:
                return picked
            lst = by_src[k]
            if round_i < len(lst):
                u, e = lst[round_i]
                if (u, e) not in seen:
                    seen.add((u, e))
                    picked.append((u, k, e))

    # 还没凑够，用原始顺序补齐
    for u, k, e in routes:
        if len(picked) >= max_probe:
            break
        if (u, e) not in seen:
            seen.add((u, e))
            picked.append((u, k, e))
    return picked


def load_channel_plan(plan_path: str | Path | None = None) -> tuple[list[str], dict[str, dict], dict]:
    """加载分层目标频道白名单与发布闸门参数；缺失时回落 DEFAULT_CHANNELS。"""
    p = Path(plan_path) if plan_path else CONFIG_DIR / "live_channel_plan.json"
    default_gates = {
        "min_channels": 25,
        "max_drop_ratio": 0.35,
        "grace_hours": 36,
        "dead_skip_days": 7,
        "source_max_fetch_fails": 3,
        "source_max_zero_yield": 5,
        "route_max_consec_fails": 3,
        "early_stop_latency_ms": 3000,
    }
    if not p.is_file():
        return list(DEFAULT_CHANNELS), {}, default_gates
    data = json.loads(p.read_text(encoding="utf-8"))
    ordered: list[str] = []
    seen: set[str] = set()
    rules: dict[str, dict] = {}
    for tier_name, cfg in (data.get("tiers") or {}).items():
        mk = int(cfg.get("max_keep", 3))
        mp = int(cfg.get("max_probe", 40))
        for raw_ch in cfg.get("channels") or []:
            norm = _normalize_channel_name(raw_ch)
            if not norm or norm in seen:
                continue
            seen.add(norm)
            ordered.append(norm)
            rules[norm] = {"tier": tier_name, "max_keep": mk, "max_probe": mp}
    gates = {**default_gates, **(data.get("publish_gates") or {})}
    return ordered or list(DEFAULT_CHANNELS), rules, gates


def check_publish_gate(
    new_channels: list[dict],
    prev_m3u_path: str | Path,
    *,
    min_channels: int = 25,
    max_drop_ratio: float = 0.35,
    force: bool = False,
) -> tuple[bool, str]:
    """四道上线闸门：非空、合法地址、最低频道门槛、防雪崩骤降保护。"""
    if not new_channels:
        return False, "empty_channels"
    for ch in new_channels:
        for r in ch.get("routes") or []:
            u = str(r.get("url") or "").strip().lower()
            if not u.startswith(("http://", "https://")):
                return False, f"invalid_url:{ch.get('channel')}"
            if "127.0.0.1" in u or "localhost" in u or "[::1]" in u:
                return False, f"loopback_url:{ch.get('channel')}"
    if force:
        return True, "forced"
    new_count = len(new_channels)
    if new_count < min_channels:
        return False, f"below_min_channels:{new_count}<{min_channels}"
    prev_path = Path(prev_m3u_path)
    if prev_path.is_file():
        try:
            prev_names = set(re.findall(r'tvg-name="([^"]+)"', prev_path.read_text(encoding="utf-8", errors="replace")))
            prev_count = len(prev_names)
            if prev_count >= min_channels:
                min_allowed = int(prev_count * (1.0 - max_drop_ratio))
                if new_count < min_allowed:
                    return False, f"avalanche_drop:{new_count}<{min_allowed}(prev={prev_count})"
        except OSError:
            pass
    return True, "ok"


def _atomic_write_text(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(content, encoding="utf-8")
    os.replace(tmp, path)


def _publish_m3u_to_cdn(serve_path: Path) -> None:
    publish_repo = Path("/opt/ponyo-publish")
    if not (publish_repo / ".git").exists():
        print("[publish] /opt/ponyo-publish 不存在，跳过 GitHub/CDN 同步")
        return
    target = publish_repo / "subscription" / "aggregated-live.m3u"
    lock_path = PONYO_ROOT / "data" / "publish_repo.lock"
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    lock_fh = None
    try:
        try:
            import fcntl as _fcntl
            lock_fh = open(lock_path, "a+", encoding="utf-8")
            _fcntl.flock(lock_fh.fileno(), _fcntl.LOCK_EX)
        except ImportError:
            lock_fh = None
        subprocess.run(["git", "-C", str(publish_repo), "fetch", "--depth", "1", "origin", "main"], check=True, timeout=60)
        subprocess.run(["git", "-C", str(publish_repo), "reset", "--hard", "origin/main"], check=True, timeout=30)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(serve_path, target)
        subprocess.run(["git", "-C", str(publish_repo), "add", "subscription/aggregated-live.m3u"], check=True, timeout=30)
        diff = subprocess.run(
            ["git", "-C", str(publish_repo), "diff", "--cached", "--name-only"],
            capture_output=True, text=True, timeout=30,
        ).stdout.strip()
        if not diff:
            print("[publish] GitHub aggregated-live.m3u 无变化，跳过推送")
            return
        subprocess.run(
            ["git", "-C", str(publish_repo), "commit", "-m", "直播聚合即时更新: aggregated-live.m3u"],
            check=True, timeout=30,
        )
        subprocess.run(["git", "-C", str(publish_repo), "push", "origin", "main"], check=True, timeout=120)
        purge_url = "https://purge.jsdelivr.net/gh/4x1ons/ponyo-tv@main/subscription/aggregated-live.m3u"
        with urllib.request.urlopen(purge_url, timeout=45) as resp:
            print(f"[publish] 已推送 GitHub 并刷新 jsDelivr CDN (HTTP {resp.status})")
    except Exception as exc:
        print(f"WARN: [publish] GitHub/CDN 即时推送跳过: {exc}")
    finally:
        if lock_fh is not None:
            try:
                import fcntl as _fcntl
                _fcntl.flock(lock_fh.fileno(), _fcntl.LOCK_UN)
            except Exception:
                pass
            lock_fh.close()


def build_channel(norm: str, routes: list[tuple[str, str, str]],
                  max_keep: int, workers: int,
                  max_probe: int = 40, per_source: int = 6,
                  global_fp: dict | None = None,
                  prev_included: set | frozenset = frozenset(),
                  max_latency_ms: int = 5000,
                  host_tracker: HostFailTracker | None = None,
                  channel_timeout: float = 20.0,
                  registry: LiveRegistry | None = None,
                  early_stop_latency_ms: int = 3000,
                  grace_hours: int = 36,
                  route_max_consec_fails: int = 3,
                  dead_skip_days: int = 7,
                  executor: concurrent.futures.ThreadPoolExecutor | None = None,
                  global_fp_lock: threading.Lock | None = None) -> dict | None:
    """测一个频道的采样线路（支持历史好线路优先 + 凑够快线早停 + 宽容期防雪崩 + 共享线程池）。"""
    # 1. 过滤 dead/banned 与跨省错配 URL，把历史已验证好线路放在最前实现秒测早停
    blocked_urls = registry.get_banned_or_dead_urls(norm) if registry is not None else set()
    source_by_url: dict[str, str] = {}
    filtered_routes: list[tuple[str, str, str]] = []
    for u, k, e in routes:
        if _is_mismatched_channel_url(norm, u):
            continue
        source_by_url.setdefault(u, k)
        if u in blocked_urls:
            continue
        filtered_routes.append((u, k, e))

    cached_good = registry.get_cached_good_routes(norm, grace_hours=grace_hours) if registry is not None else []
    cached_good = [c for c in cached_good if not _is_mismatched_channel_url(norm, c.get("url", ""))]
    cached_urls = [c["url"] for c in cached_good]
    cached_set = set(cached_urls)
    for c in cached_good:
        if c.get("source_key"):
            source_by_url.setdefault(c["url"], c["source_key"])

    sampled = sample_routes(filtered_routes, max_probe=max_probe, per_source=per_source)
    ordered_pairs: list[tuple[str, str]] = [(u, "") for u in cached_urls]
    seen_u = set(cached_urls)
    for u, _k, e in sampled:
        if u not in seen_u:
            seen_u.add(u)
            ordered_pairs.append((u, e))
    uniq = ordered_pairs

    # 2. 分批测速 + 凑够 max_keep 条快线立即早停
    results: list[dict] = []
    ok_urls: set[str] = set()
    completed_urls: set[str] = set()
    tested_urls: list[str] = []
    fast_verified = 0
    batch_size = max(1, min(workers, max_keep * 3, 10))
    deadline = time.monotonic() + channel_timeout

    for start in range(0, len(uniq), batch_size):
        if time.monotonic() >= deadline:
            break
        batch = uniq[start:start + batch_size]
        rem_timeout = max(0.5, deadline - time.monotonic())
        owns_executor = executor is None
        ex = executor if executor is not None else concurrent.futures.ThreadPoolExecutor(max_workers=min(workers, len(batch)))
        try:
            futures = {
                ex.submit(probe_route, u, e, 6, 5, max_latency_ms, host_tracker): u
                for u, e in batch
            }
            tested_urls.extend(u for u, _e in batch)
            try:
                for fut in concurrent.futures.as_completed(futures, timeout=rem_timeout):
                    fut_url = futures[fut]
                    completed_urls.add(fut_url)
                    try:
                        r = fut.result()
                    except Exception:
                        continue
                    if r:
                        r["source_key"] = source_by_url.get(r["url"], "")
                        results.append(r)
                        if r["status"] in ("verified", "sniffed"):
                            ok_urls.add(r["url"])
                            if r["status"] == "verified" and r["latency_ms"] <= early_stop_latency_ms:
                                fast_verified += 1
                            if registry is not None:
                                registry.record_route_ok(
                                    norm, r["url"],
                                    source_key=r["source_key"],
                                    latency_ms=r["latency_ms"],
                                    res_tier=r["res_tier"],
                                    res_label=r["res_label"],
                                    official_cdn=bool(r.get("official_cdn")),
                                )
                        elif r["status"] == "candidate" and r.get("official_cdn"):
                            # Do not 7-day ban whitelisted mainland candidate routes from overseas probes
                            ok_urls.add(r["url"])
                        if fast_verified >= max_keep:
                            break
            except concurrent.futures.TimeoutError:
                pass
            if not owns_executor:
                for fut in futures:
                    if not fut.done():
                        fut.cancel()
        finally:
            if owns_executor:
                ex.shutdown(wait=False, cancel_futures=True)

        if fast_verified >= max_keep:
            break

    # 只对真正执行完成的失败线路记失败（避免早停取消的在途健康线路被误杀）；
    # 尚无历史已验证线路的稀缺频道缩短冷封天数至 2 天，加速恢复缺失台。
    if registry is not None:
        eff_skip_days = min(dead_skip_days, 2) if not cached_good else dead_skip_days
        for u in completed_urls:
            if u not in ok_urls:
                registry.record_route_fail(
                    norm, u,
                    source_key=source_by_url.get(u, ""),
                    max_consec_fails=route_max_consec_fails,
                    dead_skip_days=eff_skip_days,
                    allow_probation=not cached_good,
                )

    verified = [r for r in results if r["status"] in ("verified", "sniffed")]
    if not verified:
        # 优先使用宽容期内上轮已实测通过的线路防晚高峰雪崩
        grace_fallbacks = [
            {
                "url": c["url"],
                "latency_ms": int(c.get("latency_ms") or 9999),
                "res_tier": int(c.get("res_tier") or RES_TIER["720"]),
                "res_label": c.get("res_label") or "720p",
                "status": "candidate",
                "official_cdn": bool(c.get("official_cdn")),
                "fingerprint": "",
                "source_key": c.get("source_key") or "",
            }
            for c in cached_good
            if c.get("last_ok_at")
            and c["url"] in tested_urls and c["url"] not in blocked_urls
            and not (registry is not None and registry.is_banned_or_dead(norm, c["url"]))
        ]
        if grace_fallbacks:
            print(f"    [{norm}] 本轮无实测可播线路，保留 {len(grace_fallbacks)} 条宽容期历史已验证线路")
            results = grace_fallbacks
        else:
            cands = [r for r in results if r["status"] in ("candidate", "relay")]
            if norm in prev_included and cands:
                print(f"    [{norm}] 本轮无实测可播线路，沿用上轮收录（候选线路）")
                results = cands
            else:
                print(f"    [{norm}] 无实测可播线路（仅候选/推测），不收录")
                return None

    def sort_key(r: dict) -> tuple:
        # verified 直连最优先；官方国内 CDN 优先于裸 IP / udpxy / .php 中转；>3s 高延迟降权
        url_str = str(r.get("url") or "").lower()
        status_rank = {"verified": 0, "sniffed": 1, "candidate": 2, "relay": 3}.get(r["status"], 2)
        is_relay_like = is_relay_select_url(url_str) or any(m in url_str for m in ("/udp/", "/rtp/", "/tsfile/"))
        is_raw_ip = _is_raw_ip_or_relay_stream(url_str)
        relay_rank = 1 if (is_relay_like or is_raw_ip) else 0
        official_rank = 0 if (r["status"] == "verified" and r.get("official_cdn")) else 1
        high_latency_penalty = 1 if r["latency_ms"] > 3000 else 0
        slow_penalty = 1 if (max_latency_ms > 0 and r["latency_ms"] > max_latency_ms) else 0
        return (status_rank, official_rank, relay_rank, slow_penalty, high_latency_penalty, -r["res_tier"], r["latency_ms"])

    results.sort(key=sort_key)

    # 同源中转串台去重：同一频道内, 若多条线路内容指纹相同但入口 URL 不同,
    # 说明是"一个后端套多个台名"的中转代理(如 tl.php?id=xxx 全部返回同一频道),
    # 只保留排序最优的一条, 其余降权丢弃, 避免占满 max_keep 名额。
    seen_fp: set[str] = set()
    fp_deduped = []
    dropped_same_origin = 0
    for r in results:
        fp = r.get("fingerprint") or ""
        if fp and fp in seen_fp:
            dropped_same_origin += 1
            continue
        if fp:
            seen_fp.add(fp)
        fp_deduped.append(r)
    if dropped_same_origin:
        print(f"    [同源去重] {norm}: 丢弃 {dropped_same_origin} 条串台中转线路")

    # 跨频道串台判定：同一内容指纹若已被其它频道占用(典型: tl.php?id=xxx
    # 无论 id 传什么都返回同一频道), 则本频道里这些线路全是串台, 全部丢弃。
    if global_fp is not None:
        from contextlib import nullcontext
        cross_ok = []
        dropped_cross = 0
        with (global_fp_lock if global_fp_lock is not None else nullcontext()):
            for r in fp_deduped:
                fp = r.get("fingerprint") or ""
                if fp:
                    owner = global_fp.get(fp)
                    if owner is not None and owner != norm:
                        dropped_cross += 1
                        continue
                    # 首次占用该指纹：登记归属(verified 优先登记, 避免被 candidate 抢注)
                    if owner is None or r["status"] == "verified":
                        global_fp[fp] = norm
                cross_ok.append(r)
        if dropped_cross:
            print(f"    [跨台串台] {norm}: 丢弃 {dropped_cross} 条与他台同指纹线路")
        results = cross_ok
    else:
        results = fp_deduped

    if not results:
        if cached_good:
            grace_after_cross = [
                {
                    "url": c["url"],
                    "latency_ms": int(c.get("latency_ms") or 9999),
                    "res_tier": int(c.get("res_tier") or RES_TIER["720"]),
                    "res_label": c.get("res_label") or "720p",
                    "status": "candidate",
                    "official_cdn": bool(c.get("official_cdn")),
                    "fingerprint": "",
                    "source_key": c.get("source_key") or "",
                }
                for c in cached_good
                if c.get("last_ok_at") and c["url"] not in blocked_urls
                and not (registry is not None and registry.is_banned_or_dead(norm, c["url"]))
            ]
            if grace_after_cross:
                print(f"    [{norm}] 跨台过滤后无剩余线路，保留 {len(grace_after_cross)} 条宽容期历史已验证线路")
                results = grace_after_cross
        if not results:
            return None

    # relay(参数选台中转)兜底过滤：若该频道已没有任何 verified/candidate 真实源,
    # 剩下的全是 relay, 说明此台只能靠"丢 id 的串台中转"播出, 画面必然是错的,
    # 与其输出错误画面, 不如不产出该频道(返回 None), 避免误导用户。
    has_real = any(r["status"] in ("verified", "sniffed", "candidate") for r in results)
    if not has_real:
        relay_only = [r for r in results if r["status"] == "relay"]
        if relay_only and len(relay_only) == len(results):
            print(f"    [中转兜底] {norm}: 仅剩 {len(relay_only)} 条串台中转, 无真实源, 放弃本频道")
            return None

    # 最终保留前按 URL 去重并优先保持 hostname 多样性（避免单中转故障导致全台黑屏）
    seen_url: set[str] = set()
    url_deduped = []
    for r in results:
        if r["url"] in seen_url:
            continue
        seen_url.add(r["url"])
        url_deduped.append(r)
    kept = pick_diverse_routes(url_deduped, max_keep=max_keep)
    best = kept[0]
    verified_count = sum(1 for r in results if r["status"] == "verified")
    relay_count = sum(1 for r in results if r["status"] == "relay")
    return {
        "channel": norm,
        "group": group_of(norm),
        "logo_name": LOGO_NAME.get(norm, norm.lower()),
        "routes": kept,
        "best_res": best["res_label"],
        "best_latency_ms": best["latency_ms"],
        "best_status": best["status"],
        "best_official_cdn": bool(best.get("official_cdn")),
        "tested": len(uniq),
        "total_routes": len(routes),
        "playable": len(results),
        "verified": verified_count,
        "candidate": len(results) - verified_count - relay_count,
        "relay": relay_count,
    }


def pick_diverse_routes(routes: list[dict], max_keep: int = 3) -> list[dict]:
    """按 hostname 多样性优先挑选线路，不足时按原顺序补齐。"""
    from urllib.parse import urlsplit
    if max_keep <= 0 or not routes:
        return []
    picked: list[dict] = []
    seen_hosts: set[str] = set()
    overflow: list[dict] = []
    for r in routes:
        host = (urlsplit(str(r.get("url") or "")).hostname or "").lower()
        if host and host not in seen_hosts:
            seen_hosts.add(host)
            picked.append(r)
            if len(picked) >= max_keep:
                return picked
        else:
            overflow.append(r)
    for r in overflow:
        if len(picked) >= max_keep:
            break
        picked.append(r)
    return picked


GROUP_ORDER = ("央视", "卫视", "港澳", "少儿", "体育", "电影", "纪实", "凤凰", "新闻", "教育", "其他")
_GROUP_RANK = {name: idx for idx, name in enumerate(GROUP_ORDER)}


def _natural_channel_key(name: str) -> tuple:
    raw = str(name or "").strip().upper()
    m = re.match(r"^CCTV-?(\d+)(P|\+|K)?$", raw)
    if m:
        num = int(m.group(1))
        suf = m.group(2) or ""
        suf_rank = 1 if suf in ("P", "+") else (2 if suf == "K" else 0)
        return (0, num, suf_rank, raw)
    parts = re.split(r"(\d+)", raw)
    tokens = tuple((0, int(p)) if p.isdigit() else (1, p) for p in parts if p)
    return (1, tokens)


def order_channels(
    built: list[dict],
    default_channels: list[str] = DEFAULT_CHANNELS,
) -> list[dict]:
    """严格按分组与频道号排序：央视从 CCTV1..CCTV17 依次排列，避免被测速延迟打乱。"""
    order = {name: idx for idx, name in enumerate(default_channels)}

    def _key(c: dict) -> tuple:
        grp = c.get("group") or group_of(c.get("channel") or "")
        ch = str(c.get("channel") or "")
        return (
            _GROUP_RANK.get(grp, 99),
            order.get(ch, 9999),
            _natural_channel_key(ch),
        )

    return sorted(built, key=_key)


LOGO_KEY_ALIASES: dict[str, str] = {
    "凤凰卫视": "凤凰中文",
    "北京纪实": "北京纪实科教",
}

TV_LOGO_LOCAL_DIR = PONYO_ROOT / "subscription" / "assets" / "tv-logos"


def _resolve_logo_key(channel_name: str) -> str:
    raw = str(channel_name or "").strip()
    upper = raw.upper()
    if upper in ("CCTV5P", "CCTV5+", "CCTV-5+"):
        return "CCTV5+"
    if upper in ("CCTV4K", "CCTV-4K"):
        return "CCTV4K"
    if upper.startswith("CCTV-"):
        return "CCTV" + upper[5:]
    if upper.startswith("CCTV"):
        return upper
    return LOGO_KEY_ALIASES.get(raw, raw)


def build_channel_logo_url(channel_name: str) -> str:
    """生成高可用频道 PNG 台标 URL：优先使用 api.ponyo.fun 自托管镜像，缺失时回退 jsDelivr。"""
    logo_key = _resolve_logo_key(channel_name)
    if not logo_key:
        return ""
    encoded = urllib.parse.quote(logo_key, safe="")
    if (TV_LOGO_LOCAL_DIR / f"{logo_key}.png").is_file():
        return f"https://api.ponyo.fun/assets/tv-logos/{encoded}.png"
    return f"https://gcore.jsdelivr.net/gh/fanmingming/live@main/tv/{encoded}.png"


def deduplicate_cross_channel_fingerprints(built: list[dict]) -> list[dict]:
    """按给定频道优先级顺序（央视优先）确定性执行内容指纹跨台去重，防止小台误杀 CCTV1。"""
    owner_by_fp: dict[str, str] = {}
    cleaned: list[dict] = []
    for ch in built:
        cname = str(ch.get("channel") or "")
        kept = []
        dropped = 0
        for rt in ch.get("routes") or []:
            fp = str(rt.get("fingerprint") or "").strip()
            if fp:
                owner = owner_by_fp.get(fp)
                if owner is not None and owner != cname:
                    dropped += 1
                    continue
                owner_by_fp.setdefault(fp, cname)
            kept.append(rt)
        if dropped:
            print(f"    [跨台指纹去重] {cname}: 丢弃 {dropped} 条与高优先级台同指纹线路")
        if kept:
            new_ch = dict(ch)
            new_ch["routes"] = kept
            cleaned.append(new_ch)
    return cleaned


def deduplicate_cross_channel_urls(built: list[dict]) -> list[dict]:
    """剔除跨频道复用同一直播 URL 的串台线路（按协议/主机/默认端口归一化后去重）。"""
    from collections import defaultdict
    url_claims: dict[str, list[str]] = defaultdict(list)
    for ch in built:
        cname = str(ch.get("channel") or "")
        for rt in ch.get("routes") or []:
            cu = _canonical_live_url(str(rt.get("url") or ""))
            if cu:
                url_claims[cu].append(cname)
    shared = {cu for cu, names in url_claims.items() if len(set(names)) > 1}
    if not shared:
        return built
    cleaned: list[dict] = []
    claimed_owner: dict[str, str] = {}
    for ch in built:
        cname = str(ch.get("channel") or "")
        kept = []
        for rt in ch.get("routes") or []:
            cu = _canonical_live_url(str(rt.get("url") or ""))
            if cu in shared:
                if cu not in claimed_owner:
                    claimed_owner[cu] = cname
                elif claimed_owner[cu] != cname:
                    continue
            kept.append(rt)
        if kept:
            new_ch = dict(ch)
            new_ch["routes"] = kept
            cleaned.append(new_ch)
    return cleaned


def render_m3u(channels: list[dict], epg_url: str) -> str:
    """输出标准 M3U：每条备用流均重复 #EXTINF，确保所有标准播放器都能识别备用线路。"""
    lines = [f'#EXTM3U x-tvg-url="{epg_url}"']
    for ch in channels:
        logo = build_channel_logo_url(ch["channel"])
        attr = (
            f'#EXTINF:-1 tvg-name="{ch["channel"]}" tvg-logo="{logo}" '
            f'group-title="{ch["group"]}",{ch["channel"]}'
        )
        for r in ch["routes"]:
            url = str(r.get("url") or "").strip()
            if not url:
                continue
            lines.append(attr)
            lines.append(url)
    return "\n".join(lines) + "\n"


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--output", default=str(PONYO_ROOT / "subscription" / "aggregated-live.m3u"))
    p.add_argument("--report", default=str(REPORT_DIR / "live-aggregate-report.json"))
    p.add_argument("--channels-file", default=None)
    p.add_argument("--plan", default=str(CONFIG_DIR / "live_channel_plan.json"))
    p.add_argument("--registry-db", default=str(DEFAULT_REGISTRY_DB))
    p.add_argument("--no-registry", action="store_true")
    p.add_argument("--publish-now", action="store_true", help="通过上线闸门后立即推送 GitHub 并刷新 CDN")
    p.add_argument("--force-publish", action="store_true", help="跳过数量骤降保护（谨慎使用）")
    p.add_argument("--max-keep", type=int, default=3)
    p.add_argument("--workers", type=int, default=12)
    p.add_argument("--max-probe", type=int, default=40,
                   help="每频道最多测速多少条线路(0=全部)")
    p.add_argument("--per-source", type=int, default=6,
                   help="采样时每个源最多贡献几条线路")
    p.add_argument("--epg", default="https://api.ponyo.fun/epg")
    p.add_argument("--extra-sources", default=None,
                   help="点播挖掘的 lives-screened.json, 作为额外线路来源")
    p.add_argument("--min-china", type=int, default=30,
                   help="挖掘源仅采用中国频道>=N 的")
    p.add_argument("--max-latency-ms", type=int, default=5000,
                   help="优先低于该延迟(ms)的线路；超过 2 倍直接淘汰")
    args = p.parse_args()

    t0 = time.time()
    if args.channels_file:
        targets = json.loads(Path(args.channels_file).read_text(encoding="utf-8"))
        tier_rules: dict[str, dict] = {}
        gates = {
            "min_channels": 25, "max_drop_ratio": 0.35, "grace_hours": 36,
            "dead_skip_days": 7, "source_max_fetch_fails": 3,
            "source_max_zero_yield": 5, "route_max_consec_fails": 3,
            "early_stop_latency_ms": 3000,
        }
    else:
        targets, tier_rules, gates = load_channel_plan(args.plan)
    target_set = {_normalize_channel_name(c) for c in targets if _normalize_channel_name(c)}

    registry = None if args.no_registry else LiveRegistry(args.registry_db)
    print("=== 收集候选源线路 ===")
    sources: list[dict] = []
    if registry is not None:
        # 首次或补充内置/配置种子
        for src in load_configured_live_candidates():
            u = str(src.get("url") or "").strip()
            if u:
                registry.upsert_source(
                    canonical_url=_real_url(u), url=u,
                    key=str(src.get("key") or "cfg"), name=str(src.get("name") or u),
                    origin="configured", pinned=True,
                )
        for src in EXTRA_SOURCES:
            u = str(src.get("url") or "").strip()
            if u:
                registry.upsert_source(
                    canonical_url=_real_url(u), url=u,
                    key=str(src.get("key") or "extra"), name=str(src.get("name") or u),
                    origin="builtin", pinned=False,
                )
        if args.extra_sources:
            for src in load_vod_sources(args.extra_sources, args.min_china):
                u = str(src.get("url") or "").strip()
                if u:
                    registry.upsert_source(
                        canonical_url=_real_url(u), url=u,
                        key=str(src.get("key") or "vod"), name=str(src.get("name") or u),
                        origin="vod_mined", pinned=False,
                    )
        sources = registry.list_active_sources()
        print(f"[registry] 活跃上游源: {len(sources)} 个")
    else:
        sources = load_configured_live_candidates()
        sources.extend(EXTRA_SOURCES)
        if args.extra_sources:
            sources.extend(load_vod_sources(args.extra_sources, args.min_china))

    pool = collect_routes(
        sources,
        target_set=target_set,
        registry=registry,
        min_target_routes=5,
        max_fetch_fails=int(gates["source_max_fetch_fails"]),
    )
    print(f"目标线路池: {len(pool)}/{len(target_set)} 个目标频道")

    print(f"\n=== 测速 {len(target_set)} 个目标频道（凑够即早停） ===")
    built = []
    # 上轮已收录频道（防测速波动抖动：本轮无实测线路但上轮有 -> 候选线路仍保留）
    prev_included: set[str] = set()
    out_path = Path(args.output)
    if out_path.is_file():
        try:
            prev_included = set(re.findall(
                r'tvg-name="([^"]+)"', out_path.read_text(encoding="utf-8")))
        except Exception:
            prev_included = set()
    print(f"上轮收录频道: {len(prev_included)} 个")

    # 全局内容指纹表 {指纹: 首个占用频道名}, 用于跨频道串台识别（并发探测加锁）
    global_fp: dict = {}
    global_fp_lock = threading.Lock()
    host_tracker = HostFailTracker(threshold=6)
    source_yield: dict[str, int] = {}
    probed_source_keys: set[str] = set()
    canonical_by_key = {str(s.get("key")): (s.get("canonical_url") or _real_url(str(s.get("url", "")))) for s in sources}

    channel_tasks: list[tuple[int, str, list[tuple[str, str, str]], int, int]] = []
    for i, norm in enumerate(targets, 1):
        norm = _normalize_channel_name(norm)
        if not norm:
            continue
        routes = pool.get(norm) or []
        for _u, _sk, _e in routes:
            if _sk:
                probed_source_keys.add(str(_sk))
        cached_check = registry.get_cached_good_routes(norm, grace_hours=int(gates["grace_hours"])) if registry is not None else []
        if not routes and not cached_check:
            print(f"  [{i}/{len(target_set)}] {norm}: 无线路")
            continue
        t_rule = tier_rules.get(norm) or {}
        ch_max_keep = int(t_rule.get("max_keep", args.max_keep))
        ch_max_probe = int(t_rule.get("max_probe", args.max_probe))
        channel_tasks.append((i, norm, routes, ch_max_keep, ch_max_probe))

    route_pool_workers = max(16, args.workers * 2)
    channel_workers = min(4, max(1, len(channel_tasks)))
    shared_route_pool = concurrent.futures.ThreadPoolExecutor(max_workers=route_pool_workers)
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=channel_workers) as ch_pool:
            future_map = {
                ch_pool.submit(
                    build_channel,
                    norm, routes, ch_max_keep, args.workers,
                    max_probe=ch_max_probe, per_source=args.per_source,
                    global_fp=None, prev_included=prev_included,
                    max_latency_ms=args.max_latency_ms,
                    host_tracker=host_tracker,
                    registry=registry,
                    early_stop_latency_ms=int(gates["early_stop_latency_ms"]),
                    grace_hours=int(gates["grace_hours"]),
                    route_max_consec_fails=int(gates["route_max_consec_fails"]),
                    dead_skip_days=int(gates["dead_skip_days"]),
                    executor=shared_route_pool,
                    global_fp_lock=global_fp_lock,
                ): (i, norm)
                for i, norm, routes, ch_max_keep, ch_max_probe in channel_tasks
            }
            for fut in concurrent.futures.as_completed(future_map):
                i, norm = future_map[fut]
                try:
                    ch = fut.result()
                except Exception as exc:
                    print(f"  [{i}/{len(target_set)}] {norm}: 异常 ({exc})")
                    continue
                if ch:
                    built.append(ch)
                    for rt in ch.get("routes") or []:
                        sk = str(rt.get("source_key") or "")
                        if sk and rt.get("status") in ("verified", "sniffed"):
                            source_yield[sk] = source_yield.get(sk, 0) + 1
                    status_mark = "V" if ch["best_status"] == "verified" else "~"
                    print(
                        f"  [{i}/{len(target_set)}] {norm}: {ch['playable']}/{ch['tested']} 可用 "
                        f"(verified={ch['verified']} candidate={ch['candidate']}), "
                        f"首选 {status_mark}{ch['best_res']} {ch['best_latency_ms']}ms"
                    )
                else:
                    print(f"  [{i}/{len(target_set)}] {norm}: 全部不可用")
    finally:
        shared_route_pool.shutdown(wait=False, cancel_futures=True)

    # 回写上游源产出统计：仅对真正参与本轮探测的源更新产出/零产出计数
    if registry is not None:
        for sk in probed_source_keys:
            cu = canonical_by_key.get(sk)
            if not cu:
                continue
            registry.record_yield_result(
                cu,
                verified_count=source_yield.get(sk, 0),
                max_zero_yield=int(gates["source_max_zero_yield"]),
            )

    built = order_channels(built, default_channels=targets)
    built = deduplicate_cross_channel_fingerprints(built)
    built = deduplicate_cross_channel_urls(built)
    gate_ok, gate_reason = check_publish_gate(
        built,
        out_path,
        min_channels=int(gates["min_channels"]),
        max_drop_ratio=float(gates["max_drop_ratio"]),
        force=args.force_publish,
    )
    m3u_text = render_m3u(built, args.epg)
    published = False
    if gate_ok:
        _atomic_write_text(out_path, m3u_text)
        published = True
        if args.publish_now:
            _publish_m3u_to_cdn(out_path)
    else:
        print(f"WARN: 上线闸门未通过 ({gate_reason})，保留线上现有 {out_path}")
        try:
            from ponyo_source_manager.core.alerts import send_webhook_alert
            send_webhook_alert("直播发布闸门拦截", f"{gate_reason} (built={len(built)})", level="warn")
        except Exception:
            pass

    report = {
        "generated_at": _now(),
        "elapsed_s": round(time.time() - t0, 1),
        "target_channels": len(target_set),
        "built_channels": len(built),
        "published": published,
        "gate_reason": gate_reason,
        "registry_summary": registry.summary() if registry is not None else None,
        "channels": built,
        "missing": sorted(target_set - {c["channel"] for c in built}),
    }
    Path(args.report).parent.mkdir(parents=True, exist_ok=True)
    Path(args.report).write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(f"\n完成: {len(built)}/{len(target_set)} 频道, 闸门={gate_reason}, published={published}, 耗时 {report['elapsed_s']}s")
    print(f"m3u: {out_path} ({len(m3u_text)}B), 报告: {args.report}")


if __name__ == "__main__":
    main()
