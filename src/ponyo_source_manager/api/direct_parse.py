#!/usr/bin/env python3
"""无损云直连解析（VIP 解析替换方案）

原理与 88lin/video_vip 的"无损云直连"相同：
按片名搜索上游苹果 CMS 采集站 -> 命中条目 -> 拉详情解析 vod_play_url
-> 按集数选出对应 m3u8 -> 返回给 App 直接播放（parse:0，无需 WebView）。

与旧 Playwright VIP 解析的区别：
- 不碰官方页面/不模拟浏览器，只调采集站 JSON API（稳定得多）
- 输入是"片名+集数"（App 端 mVodInfo 已持有），不是官方 URL
- 多源并发 + 候选排序，单源故障不影响整体可用性

实测基线（2026-09-10）：
- 量子采集 lziapi 搜"狂飙" 67 条候选，精确命中 id=47131，77 集 vod_play_url
- share 链接（HTML 播放页）内嵌带 sign 的 m3u8 相对路径，拼接后可直接播放
- 子索引 -> ts 分片首字节 0x47（合法 MPEG-TS），全链路真实出流
"""

import asyncio
import re
import sqlite3
import time
from pathlib import Path
from typing import Optional
from urllib.parse import urljoin

import httpx

from ponyo_source_manager.core.common import DATA_DIR
from ponyo_source_manager.core.source_filters import canonical_api_key, is_adult_source, is_blocked_or_dead_api

# ---------------------------------------------------------------------------
# 上游采集源白名单
# ---------------------------------------------------------------------------
# 精选 TVBox 生态最主流、实测可用的苹果 CMS 采集源。
# 顺序即优先级：命中多个候选时，先按"片名匹配度"排序，同分再按源顺序。
# 后续可从 sources.db 按 conn_probe 健康度动态扩展（阶段 2）。
DIRECT_SOURCES: list = [
    # 量子采集：实测搜索"狂飙"67 条结果，精确命中，77 集全量 vod_play_url
    {"name": "lzm3u8", "api": "https://cj.lziapi.com/api.php/provide/vod"},
    # 非凡采集：老牌源，片库大
    {"name": "ffm3u8", "api": "http://ffzy.tv/api.php/provide/vod"},
    # 暴风采集
    {"name": "bfm3u8", "api": "https://bfzyapi.com/api.php/provide/vod"},
    # 卧龙采集
    {"name": "wlm3u8", "api": "https://wolongzyw.com/api.php/provide/vod"},
]

# 单源搜索/详情超时（秒）。并发场景下不宜过长，慢源直接放弃。
SOURCE_TIMEOUT = 8.0
# share 播放页解析超时（秒）
SHARE_TIMEOUT = 10.0
# 通用 UA（部分采集站校验 UA，空 UA 会被拒）
UA = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) ponyo-direct/1.0"}

# 集名归一化：提取"第01集"/"01"/"EP1"/"第1回"里的数字 -> int
_EP_NUM_RE = re.compile(r"(\d+)")
# share 页内嵌 m3u8 引用：匹配 /path/index.m3u8?sign=xxx 这类相对/绝对地址
_M3U8_REF_RE = re.compile(r"""["']([^"']*?\.m3u8[^"']*)["']""")

# 非正片衍生条目：预告/花絮/解说等。命中后分数清零，避免被前缀匹配当成正片。
# MV 只在独立 token 时命中，避免误伤片名里偶然出现的连续字母。
_NON_FEATURE_RE = re.compile(
    r"预告|花絮|片花|特辑|电影解说|解说|短评|幕后|采访|(?<![A-Za-z])MV(?![A-Za-z])",
    re.I,
)


# ---------------------------------------------------------------------------
# 工具函数
# ---------------------------------------------------------------------------
def norm_ep_number(ep_name):
    """集名 -> 集号。"第01集"->1，"EP12"->12，"01"->1，无数字->None。"""
    if not ep_name:
        return None
    m = _EP_NUM_RE.search(ep_name)
    return int(m.group(1)) if m else None



# ---------------------------------------------------------------------------
# 语言版本归一化（四平台统一处理：腾讯/爱奇艺/优酷/芒果）
# ---------------------------------------------------------------------------
# 各平台多语言版本命名格式（2026-09-11 实测）：
#   腾讯:   "小猪佩奇 第12季[普通话版]"   方括号后缀 + 阿拉伯数字季
#   爱奇艺: "小猪佩奇 第12季 英文版"     空格尾缀（无括号）+ 阿拉伯数字季
#   优酷:   "小猪佩奇 第十二季"          无语言后缀 + 中文数字季
#   芒果:   "小猪佩奇 第十二季"          无语言后缀 + 中文数字季（detail.language 有语言字段）
# 采集站条目是基础名（"小猪佩奇第九季"），无语言后缀、无语言线路。
# 带后缀的 title 比采集站名更长，三档匹配（精确/前缀/包含）全部落空 -> miss。
# 处理策略：先剥离语言后缀再匹配，同时保留语言标记用于感知比对（防串台）。
_LANG_TOKEN = (
    r'普通话版?|国语版?|国语中字|中文版?|中文|'          # 中文系（含 B站"（中文）"写法）
    r'粤语版?|粤语中字|'
    r'英文版?|英语版?|原声版?|原版|'                    # 英文/原声系
    r'日语版?|日语中字|台配版?|台语版?|配音版?|中配版?'
)
# 方括号/圆括号包裹式（腾讯）：[普通话版] 【英文版】 （粤语版）
_LANG_BRACKET_RE = re.compile(r'[\[【（(]\s*(' + _LANG_TOKEN + r')\s*[\]】)）]\s*$')
# 空格尾缀式（爱奇艺）：" 第12季 英文版" 结尾的裸语言词。
# 必须锚定行尾且要求前导分隔符，避免误剥正常片名中部的"国语"字样（如"中国语言大会"）。
_LANG_TAIL_RE = re.compile(r'[\s·\-]+\s*(' + _LANG_TOKEN + r')\s*$')
# 语言标记归一化：把各种写法收敛到语义桶，供感知比对
_LANG_BUCKET = {
    "普通话": "mandarin", "国语": "mandarin", "中文": "mandarin", "中配": "mandarin", "配音": "mandarin", "台配": "mandarin", "台语": "mandarin",
    "粤语": "cantonese",
    "英文": "english", "英语": "english", "原声": "english", "原版": "english",
    "日语": "japanese",
}
# 中文数字映射（季数归一化："第九季"->9，"第十二季"->12，"二十一"->21）
_CN_DIGITS = {"一": 1, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
_CN_UNITS = {"十": 10, "百": 100}


def _cn_to_int(s):
    """中文数字 -> int。支持 一~九百九十九（"九"->9，"十二"->12，"二十一"->21，"一百零二"->102 的简式）。"""
    if s is None:
        return None
    s = str(s).strip()
    if s.isdigit():
        return int(s)
    total, num = 0, 0
    for ch in s:
        if ch in _CN_DIGITS:
            num = _CN_DIGITS[ch]
        elif ch in _CN_UNITS:
            unit = _CN_UNITS[ch]
            # "十"前无数字（"十二"）按 1 处理；有数字（"二十"）先乘再进位
            total += (num if num else 1) * unit
            num = 0
        elif ch == "零":
            continue
    return total + num


def _strip_lang_suffix(s):
    """剥离语言后缀（方括号式优先，其次空格尾缀式）。返回 (剥离后字符串, 语言桶 or None)。"""
    lang = None
    m = _LANG_BRACKET_RE.search(s)
    if m:
        for kw, bucket in _LANG_BUCKET.items():
            if kw in m.group(1):
                lang = bucket
                break
        s = _LANG_BRACKET_RE.sub("", s)
    else:
        m = _LANG_TAIL_RE.search(s)
        if m:
            for kw, bucket in _LANG_BUCKET.items():
                if kw in m.group(1):
                    lang = bucket
                    break
            s = _LANG_TAIL_RE.sub("", s)
    return s.strip(), lang


def norm_title(title):
    """
    客户端 title 归一化（四平台统一入口）。
    返回 (归一化title, 语言桶 or None, 季数 or None)：
      腾讯:   "小猪佩奇 第12季[普通话版]" -> ("小猪佩奇 第12季", "mandarin", 12)
      爱奇艺: "小猪佩奇 第12季 英文版"    -> ("小猪佩奇 第12季", "english",  12)
      优酷:   "小猪佩奇 第十二季"         -> ("小猪佩奇 第十二季", None,     12)
      芒果:   "小猪佩奇 第十二季"         -> ("小猪佩奇 第十二季", None,     12)
    1) 剥语言后缀（保留语言标记供感知比对）
    2) 提取季数（"第12季"/"第十二季"/"第2部" -> int，供 R2 系列兜底搜索）
    """
    if not title:
        return title, None, None
    t, lang = _strip_lang_suffix(title)
    # 季数提取：兼容 阿拉伯("第12季") 与 中文数字("第十二季"，优酷/芒果格式）
    sm = re.search(r'第([0-9一二三四五六七八九十百零]+)[季部]', t)
    season = _cn_to_int(sm.group(1)) if sm else None
    return t, lang, season


def norm_name_for_cmp(name):
    """
    比较键归一化（请求侧与候选侧共用）：去空白 + 中文数字季->阿拉伯 + 剥语言后缀。
    两侧格式差异（括号/空格/中文数字）全部抹平：
      请求(腾讯):   "小猪佩奇 第12季[普通话版]" -> "小猪佩奇第12季"
      请求(优酷):   "小猪佩奇 第十二季"         -> "小猪佩奇第12季"
      候选(采集站): "小猪佩奇第九季"            -> "小猪佩奇第9季"
      候选(采集站): "小猪佩奇 第12季"           -> "小猪佩奇第12季"
    """
    # 先剥语言后缀再去空白：空格尾缀式（爱奇艺" 英文版"）依赖前导空格做锚点，
    # 若先去空白会把"英文版"紧贴片名导致无法识别（实测踩坑）。
    s, _ = _strip_lang_suffix(name or '')
    s = re.sub(r'\s+', '', s)
    # 中文数字季/部 -> 阿拉伯（"第十二季"->"第12季"，"第二十一部"->"第21部"）
    def _rep(m):
        return '第%d%s' % (_cn_to_int(m.group(1)), m.group(2))
    s = re.sub(r'第([一二三四五六七八九十百零]+)([季部])', _rep, s)
    return s.strip()

def _non_feature_haystack(vod):
    """片名/类型/分类/备注拼成一段文本，供非正片关键词扫描。"""
    if not vod:
        return ""
    return " ".join(
        str(vod.get(k) or "")
        for k in ("vod_name", "type_name", "vod_class", "vod_remarks")
    )


def is_non_feature(vod, title=None):
    """True=预告/花絮/解说等衍生条目。

    请求本身带这些词时放行（用户就是要预告）。否则只要候选名、类型、
    分类或备注命中关键词，就视为非正片。
    """
    if title and _NON_FEATURE_RE.search(str(title)):
        return False
    return bool(_NON_FEATURE_RE.search(_non_feature_haystack(vod)))


def _candidate_score(vod, title, lang_bucket=None):
    """
    单条候选打分（rank_candidates 与 direct_resolve 过滤共用同一套分数）。
    匹配档位（高->低）：
      4.0  精确命中（归一化比较键完全相等）
      3.0  前缀命中（候选键以 title 键开头，"狂飙 第二部"）
      2.0  包含命中（"狂飙223[电影解说]"，最低可信档）
      1.0  系列前缀命中（剥季数后的系列名前缀，"小猪佩奇"系全部命中）
           —— 仅当请求带季数时才有意义，由 direct_resolve 的 R2 轮启用
    语言感知（仅请求带语言标记时启用，普通内容行为与旧版完全一致）：
      候选名带一致语言字样 +0.5（优先）；带冲突语言字样 -2.0（沉底防串台）。
      例：请求 mandarin（普通话版），候选"XX[粤语版]"直接出局。
    """
    name = (vod.get("vod_name") or "").strip()
    if not name:
        return 0
    if is_non_feature(vod, title):
        return 0
    norm_t, lang_t, season = norm_title(title)
    cmp_t = norm_name_for_cmp(norm_t)
    if not cmp_t:
        return 0
    cmp_n = norm_name_for_cmp(name)
    s = 0
    if cmp_n == cmp_t:
        s = 4.0                                   # 归一化精确命中
    elif cmp_n.startswith(cmp_t):
        s = 3.0                                   # 前缀命中
    elif cmp_t in cmp_n:
        s = 2.0                                   # 包含命中
    else:
        # 系列前缀兜底：请求带季数时，剥掉季数的系列名做前缀比较
        # （"小猪佩奇第12季" vs 候选"小猪佩奇第9季" -> 系列"小猪佩奇"前缀命中）
        if season:
            series = re.sub(r'第\d+[季部]', '', cmp_t)
            if series and cmp_n.startswith(series):
                s = 1.0
    if s <= 0:
        return 0
    # ---- 语言感知 ----
    effective_lang = lang_bucket or lang_t
    if effective_lang:
        for kw, bucket in _LANG_BUCKET.items():
            if kw in name:
                s += 0.5 if bucket == effective_lang else -2.0  # 一致加分 / 冲突沉底
                break
    return s


def rank_candidates(title, items):
    """候选排序：按 _candidate_score 降序（语言感知版，四平台统一）。"""
    return sorted(items, key=lambda v: _candidate_score(v, title), reverse=True)

def pick_episode(play_url, ep_index):
    """从 vod_play_url 选出对应集的播放地址。

    vod_play_url 格式（苹果 CMS 标准）：
        "第01集$URL1#第02集$URL2#...$$$另一线路第01集$URL..."
    返回 (url, ep_label)：ep_label 是命中的集名/资源标签（如 "HD中字"），
    供调用方做语言标注判断（普通话请求 vs 原声中字资源）。
    - '#' 分隔同一线路的集
    - '$' 分隔 集名 与 地址
    - '$$$' 分隔多线路（只取第一条线路，与 children.py MAX_PLAY_LINES=1 约定一致）

    匹配策略：
    1. ep_index 有效 -> 按"集名归一化数字 == ep_index"匹配
    2. 匹配不到（上游集数命名不规则/总数不一致）-> 集数越界时取最后可用集
    3. 单集影片（电影）-> 直接取第一条
    """
    if not play_url:
        return None, None
    lines = [l for l in play_url.split("$$$") if l.strip()]
    if not lines:
        return None, None
    # 优先选直接含 .m3u8 地址的线路（避免前排 HTML 分享页线路拉低命中率）
    chosen_eps: list[str] = []
    fallback_eps: list[str] = []
    for line in lines:
        cand = [e for e in line.split("#") if "$" in e]
        if not cand:
            continue
        if not fallback_eps:
            fallback_eps = cand
        if any(".m3u8" in e.partition("$")[2].split("?")[0].lower() for e in cand):
            chosen_eps = cand
            break
    eps = chosen_eps or fallback_eps
    if not eps:
        return None, None

    # 单集（电影/综艺单期）：直接返回第一条
    if len(eps) == 1:
        name, _, url = eps[0].partition("$")
        return url, name

    if ep_index is not None:
        max_ep = None
        for e in eps:
            name, _, url = e.partition("$")
            num = norm_ep_number(name)
            if num == ep_index:
                return url, name
            if num is not None and (max_ep is None or num > max_ep):
                max_ep = num
        # 仅在明确越界（如上游只有 39 集而请求第 40 集）时兜底取最后一集
        if max_ep is not None and ep_index > max_ep:
            name, _, url = eps[-1].partition("$")
            return url, name
    return None, None


async def resolve_share_link(client, url):
    """share 播放页 -> 真实 m3u8。

    量子采集的 vod_play_url 里，新集是 share 链接（HTML 播放页），
    旧集是直链 m3u8。share 页内嵌带 sign 的 m3u8 相对路径：
        /20251024/2700_ed34a79a/index.m3u8?sign=6557dbc5...
    实测拼接后可直接播放（ts 首字节 0x47）。
    """
    # 已经是 m3u8 直链 -> 原样返回
    if ".m3u8" in url.split("?")[0]:
        return url
    try:
        from ponyo_source_manager.core import net as _net
        cur_url = url
        r = None
        for _ in range(4):
            await asyncio.to_thread(_net.check_public_url, cur_url, 5.0)
            r = await client.get(cur_url, timeout=SHARE_TIMEOUT, headers=UA,
                                 follow_redirects=False)
            if r.status_code in (301, 302, 303, 307, 308):
                loc = r.headers.get("location") or r.headers.get("Location")
                if not loc:
                    return None
                cur_url = urljoin(str(r.url), loc)
                continue
            break
        if r is None or r.status_code >= 400:
            return None
        m = _M3U8_REF_RE.search(r.text)
        if not m:
            return None
        # 相对路径 -> 拼绝对地址（urljoin 自动处理 / 开头与相对两种情况）
        return urljoin(str(r.url), m.group(1))
    except Exception:
        return None


# ---------------------------------------------------------------------------
# 搜索 / 详情
# ---------------------------------------------------------------------------
async def search_source(client, api, title):
    """单源搜索：ac=videolist&wd=片名。失败返回空列表（不抛异常打断并发）。"""
    try:
        if isinstance(client, httpx.AsyncClient):
            from ponyo_source_manager.core import net as _net
            await asyncio.to_thread(_net.check_public_url, api, SOURCE_TIMEOUT)
        r = await client.get(api, params={"ac": "videolist", "wd": title},
                             timeout=SOURCE_TIMEOUT, headers=UA, follow_redirects=False)
        r.raise_for_status()
        data = r.json()
        return data.get("list") or []
    except Exception:
        return []


async def fetch_detail(client, api, vod_id):
    """单源详情：ac=detail&ids=id -> 返回 vod 条目（含 vod_play_url）。"""
    try:
        if isinstance(client, httpx.AsyncClient):
            from ponyo_source_manager.core import net as _net
            await asyncio.to_thread(_net.check_public_url, api, SOURCE_TIMEOUT)
        r = await client.get(api, params={"ac": "detail", "ids": str(vod_id)},
                             timeout=SOURCE_TIMEOUT, headers=UA, follow_redirects=False)
        r.raise_for_status()
        lst = r.json().get("list") or []
        return lst[0] if lst else None
    except Exception:
        return None


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------
def _season_of_name(name):
    """候选名 -> 季数（归一化比较键层面提取，"第十二季"/"第12季" -> 12，无季 -> 0）。"""
    m = re.search(r'第(\d+)[季部]', norm_name_for_cmp(name or ""))
    return int(m.group(1)) if m else 0


# 中文配音标记：集名/资源标签里出现这些词，才认为该资源真的有中文配音音轨。
# 注意 "中字"（中文字幕）不算配音 —— 原声中字是"原声对白 + 中文字幕"。
_DUB_MARKERS = ("国语", "普通话", "中文配音", "中配", "台配", "国配", "配音版")
# 原声标记：出现这些词可确定资源是原声对白（即使带中文字幕也不是中文配音）
_ORIG_MARKERS = ("原声", "原版", "英文", "英语", "日语", "粤语")


def _dub_state(ep_label, vod_name=""):
    """
    判断命中资源是否为中文配音版。
    返回 "dub"（有配音标记）/ "orig"（有原声标记）/ "unknown"（无任何标记）。
    检查顺序：集名标签优先（资源粒度），其次候选片名（条目粒度）。
    """
    text = f"{ep_label or ''} {vod_name or ''}"
    if any(m in text for m in _DUB_MARKERS):
        return "dub"
    if any(m in text for m in _ORIG_MARKERS):
        return "orig"
    return "unknown"


_DYNAMIC_CACHE: dict[str, object] = {"at": 0.0, "sources": None}
_DYNAMIC_CACHE_TTL_S = 600.0


def load_dynamic_direct_sources(
    db_path: str | Path | None = None,
    *,
    max_extra: int = 4,
    force_refresh: bool = False,
) -> list[dict]:
    """Merge top-scored FHD/UHD non-adult MacCMS endpoints from sources.db after DIRECT_SOURCES."""
    now = time.monotonic()
    if (
        not force_refresh
        and db_path is None
        and _DYNAMIC_CACHE["sources"] is not None
        and (now - float(_DYNAMIC_CACHE["at"])) < _DYNAMIC_CACHE_TTL_S
    ):
        return list(_DYNAMIC_CACHE["sources"])  # type: ignore[arg-type]

    target_db = Path(db_path) if db_path else (DATA_DIR / "sources.db")
    merged = list(DIRECT_SOURCES)
    seen = {canonical_api_key(s["api"]) for s in merged}

    if target_db.is_file() and max_extra > 0:
        try:
            from ponyo_source_manager.core.db import connect as _db_connect, utc_cutoff_iso
            cutoff_7d = utc_cutoff_iso(days=7)
            con = _db_connect(target_db, readonly=True)
            try:
                rows = con.execute(
                    "SELECT r.name, r.api, COALESCE(MAX(s.total_score), 0) AS best_score "
                    "FROM media_probe mp "
                    "JOIN norm_source n ON n.fingerprint = mp.fingerprint "
                    "JOIN raw_source r ON r.id = n.raw_id "
                    "LEFT JOIN list_state ls ON ls.fingerprint = mp.fingerprint "
                    "LEFT JOIN score_snapshot s ON s.fingerprint = mp.fingerprint AND s.scored_at >= ? "
                    "WHERE mp.success = 1 "
                    "AND mp.quality_tier IN ('fhd', 'uhd') "
                    "AND COALESCE(ls.state, 'candidate') <> 'deny' "
                    "AND (r.api LIKE '%/api.php/provide/vod%' OR r.api LIKE '%/provide/vod%') "
                    "GROUP BY n.fingerprint "
                    "ORDER BY (MAX(mp.quality_tier = 'uhd')) DESC, best_score DESC "
                    "LIMIT ?",
                    (cutoff_7d, max_extra * 6),
                ).fetchall()
            finally:
                con.close()

            added = 0
            for name, api, _score in rows:
                api_s = str(api or "").strip()
                name_s = str(name or "").strip()
                if not api_s.startswith(("http://", "https://")):
                    continue
                if is_adult_source(name_s, api_s) or is_blocked_or_dead_api(api_s):
                    continue
                ckey = canonical_api_key(api_s)
                if not ckey or ckey in seen:
                    continue
                seen.add(ckey)
                merged.append({"name": name_s or ckey.split("/")[0], "api": api_s})
                added += 1
                if added >= max_extra:
                    break
        except sqlite3.Error:
            pass

    if db_path is None:
        _DYNAMIC_CACHE["at"] = now
        _DYNAMIC_CACHE["sources"] = list(merged)
    return merged


def _collect_ranked(title, results, min_score=2.0, lang_bucket=None, sources=None):
    """Aggregate candidates across sources sorted globally by (-score, source_idx)."""
    pool = sources if sources is not None else DIRECT_SOURCES
    scored = []
    for src_idx, (src, items) in enumerate(zip(pool, results)):
        for vod in items or ():
            score = _candidate_score(vod, title, lang_bucket)
            if score < min_score:
                continue
            if is_non_feature(vod, title):
                continue
            scored.append((-score, src_idx, vod, src))
    scored.sort(key=lambda item: (item[0], item[1]))
    return [(vod, src) for _neg_score, _src_idx, vod, src in scored]


async def _try_ranked(
    client,
    ranked,
    ep_index,
    req_season=None,
    lang_bucket=None,
    title=None,
):
    """
    逐候选尝试出流：拉详情 -> 详情非正片复核 -> 选集 -> share 解析，直到成功（最多前 5 个）。
    req_season: 请求季数（R2 系列兜底时传入）。命中候选季数 != 请求季数时
    jxFrom 加"~近似季"标注（App 端 Toast 显示"解析来自: direct:xxx~近似季"，
    用户可感知内容差异）；季数恰好一致（如采集站最新季==请求季）则视为精确命中不标注。
    lang_bucket: 请求语言桶（mandarin 等）。请求普通话但命中资源无中文配音标记
    （"HD中字"/"高清"等原声中字资源）时，jxFrom 加"~原声中字"标注，
    让用户知道当前流是原声对白+中文字幕，不是中文配音。
    """
    for vod, src in ranked[:5]:
        detail = await fetch_detail(client, src["api"], vod.get("vod_id"))
        if not detail:
            continue
        if title and is_non_feature(detail, title):
            continue
        raw_url, ep_label = pick_episode(detail.get("vod_play_url", ""), ep_index)
        if not raw_url:
            continue
        m3u8 = await resolve_share_link(client, raw_url)
        if m3u8:
            approx = req_season is not None and _season_of_name(vod.get("vod_name") or "") != req_season
            tag = "direct:" + src["name"] + ("~近似季" if approx else "")
            # 语言标注：请求普通话，但资源实际是原声中字（无配音标记）-> 提示用户
            if lang_bucket == "mandarin":
                dub = _dub_state(ep_label, vod.get("vod_name") or "")
                if dub != "dub":
                    tag += "~原声中字"
            return {"url": m3u8, "parse": 0, "jxFrom": tag}
    return None


_DIRECT_RESOLVE_CACHE: dict[str, tuple[float, dict | None]] = {}
_DIRECT_RESOLVE_TTL = 600.0
_DIRECT_NEG_TTL = 90.0
_DIRECT_INFLIGHT: dict[str, asyncio.Task] = {}
_DIRECT_HTTP_CLIENT: httpx.AsyncClient | None = None


def _get_direct_http_client() -> httpx.AsyncClient:
    global _DIRECT_HTTP_CLIENT
    if _DIRECT_HTTP_CLIENT is None or _DIRECT_HTTP_CLIENT.is_closed:
        _DIRECT_HTTP_CLIENT = httpx.AsyncClient(follow_redirects=False, trust_env=False)
    return _DIRECT_HTTP_CLIENT


def _store_direct_cache(cache_key: str, value: dict | None, *, ttl: float | None = None) -> None:
    now = time.monotonic()
    if len(_DIRECT_RESOLVE_CACHE) >= 256:
        expired = [k for k, (exp, _v) in _DIRECT_RESOLVE_CACHE.items() if exp <= now]
        for k in expired:
            _DIRECT_RESOLVE_CACHE.pop(k, None)
        while len(_DIRECT_RESOLVE_CACHE) >= 220:
            oldest_k = min(_DIRECT_RESOLVE_CACHE, key=lambda k: _DIRECT_RESOLVE_CACHE[k][0])
            _DIRECT_RESOLVE_CACHE.pop(oldest_k, None)
    eff_ttl = (_DIRECT_RESOLVE_TTL if value is not None else _DIRECT_NEG_TTL) if ttl is None else ttl
    _DIRECT_RESOLVE_CACHE[cache_key] = (now + eff_ttl, value)


async def _do_direct_resolve(norm_t, lang_bucket, season, ep_index, cache_key):
    # trust_env=False: 忽略系统代理环境变量（服务器环境 ALL_PROXY 为畸形 IPv6，会导致 httpx InvalidURL）
    sources = await asyncio.to_thread(load_dynamic_direct_sources)
    client = _get_direct_http_client()
    # ---------- R1：归一化 title 搜索 ----------
    results = await asyncio.gather(
        *(search_source(client, s["api"], norm_t) for s in sources)
    )
    ranked = _collect_ranked(
        norm_t, results, min_score=2.0, lang_bucket=lang_bucket, sources=sources
    )
    hit = await _try_ranked(
        client, ranked, ep_index, lang_bucket=lang_bucket, title=norm_t
    )
    if hit:
        _store_direct_cache(cache_key, hit)
        return hit

    # ---------- R2：系列名兜底（仅带季数的请求） ----------
    if season:
        # 剥季数得系列名（比较键层面操作，"小猪佩奇第12季"->"小猪佩奇"）
        series_key = re.sub(r'第\d+[季部]', '', norm_name_for_cmp(norm_t))
        if series_key and series_key != norm_name_for_cmp(norm_t):
            results2 = await asyncio.gather(
                *(search_source(client, s["api"], series_key) for s in sources)
            )
            ranked2 = _collect_ranked(
                series_key, results2, min_score=1.0, lang_bucket=lang_bucket, sources=sources
            )
            if ranked2:
                # 同系列多季时取"最新季"：按候选名里的季数取最大
                ranked2.sort(key=lambda vs: _season_of_name(vs[0].get("vod_name") or ""), reverse=True)
                hit = await _try_ranked(
                    client,
                    ranked2,
                    ep_index,
                    req_season=season,
                    lang_bucket=lang_bucket,
                    title=series_key,
                )
                if hit:
                    _store_direct_cache(cache_key, hit)
                    return hit
    _store_direct_cache(cache_key, None)
    return None


async def direct_resolve(title, ep_name=None, ep_index=None, lang=None):
    """
    无损云直连主流程（多轮搜索 + 负缓存 + singleflight 并发合并）。
    """
    if not title:
        return None
    norm_t, lang_bucket, season = norm_title(title)
    # 显式 lang 参数优先（App 端从片名提取，服务器入口透传）
    if lang:
        for kw, bucket in _LANG_BUCKET.items():
            if kw in str(lang):
                lang_bucket = bucket
                break
    if ep_index is None:
        ep_index = norm_ep_number(ep_name)

    cache_key = f"{norm_t}|{ep_index}|{lang_bucket or ''}|{season or ''}"
    now_m = time.monotonic()
    hit = _DIRECT_RESOLVE_CACHE.get(cache_key)
    if hit is not None and hit[0] > now_m:
        return hit[1]

    inflight = _DIRECT_INFLIGHT.get(cache_key)
    if inflight is not None:
        return await asyncio.shield(inflight)

    task = asyncio.create_task(_do_direct_resolve(norm_t, lang_bucket, season, ep_index, cache_key))
    _DIRECT_INFLIGHT[cache_key] = task

    def _cleanup_inflight(finished: asyncio.Task, key: str = cache_key) -> None:
        if _DIRECT_INFLIGHT.get(key) is finished:
            _DIRECT_INFLIGHT.pop(key, None)

    task.add_done_callback(_cleanup_inflight)
    return await asyncio.shield(task)