#!/usr/bin/env python3
"""儿童聚合服务 (FastAPI)
提供标准 TVBox/MacCMS JSON 接口。
数据库只保存源内 ID 和集数映射，不长期保存过期的播放 URL。
在收到请求时，实时解析（或借助缓存）分发到各子源。
"""

import asyncio
import hashlib
import json
import os
import re
import sqlite3
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Optional

import httpx
import uvicorn
from fastapi import FastAPI, HTTPException, Query, Request
from fastapi.responses import FileResponse, JSONResponse

from ponyo_source_manager.core import net
from ponyo_source_manager.core.common import CODE_DIR, DATA_DIR
from ponyo_source_manager.core.db import connect as db_connect
from ponyo_source_manager.api.quality_query import query_quality
from ponyo_source_manager.api.direct_parse import direct_resolve
from ponyo_source_manager.publishing.children_aggregate import (
    is_maccms_endpoint,
    is_playable_media_url,
    maccms_play_fields,
    _maccms_request_url,
)

# 详情/播放解析走 drpy2 适配器（容器内通过容器名访问 drpy-node；宿主 127.0.0.1 在容器内不可达）
os.environ.setdefault("DRPY2_ADAPTER", "/app/drpy2/drpys-http-adapter.js")
os.environ.setdefault("DRPY2_BASE_URL", "http://ponyo-drpy-node:5757")
os.environ.setdefault(
    "DRPY2_CONFIG_URL", "http://ponyo-drpy-node:5757/config/1?pwd=ponyo-local-drpy")


# DB 初始化：为 Children API 专门设计映射表
def init_children_db():
    con = sqlite3.connect(str(DATA_DIR / "children_cache.db"))
    # videos: id, type_id, name, pic, latest, source_fp, source_id, api, ext
    con.execute("""
        CREATE TABLE IF NOT EXISTS videos (
            id TEXT PRIMARY KEY,
            type_id TEXT,
            name TEXT,
            pic TEXT,
            latest TEXT,
            source_fp TEXT,
            source_id TEXT,
            api TEXT,
            ext TEXT
        )
    """)
    con.execute("CREATE INDEX IF NOT EXISTS idx_children_videos_type_id ON videos(type_id)")
    con.execute("CREATE INDEX IF NOT EXISTS idx_children_videos_name ON videos(name)")
    con.commit()
    con.close()


from concurrent.futures import ThreadPoolExecutor

# drpy 子进程解析专用线程池：限制并发，防止批量 detail 拉起过多 node 进程
# 占满 CPU/内存。4 个 worker 足以应付 TV 端详情页加载，又不会拖垮容器。
_DRPY_EXECUTOR = ThreadPoolExecutor(max_workers=4, thread_name_prefix="drpy")
_HTTP_CLIENT: httpx.AsyncClient | None = None


@asynccontextmanager
async def lifespan(app: FastAPI):
    global _HTTP_CLIENT
    init_children_db()
    _HTTP_CLIENT = httpx.AsyncClient(timeout=20.0, follow_redirects=True, trust_env=False)
    try:
        yield
    finally:
        if _HTTP_CLIENT is not None:
            await _HTTP_CLIENT.aclose()
            _HTTP_CLIENT = None
        if _EPG_HTTP_CLIENT is not None and not _EPG_HTTP_CLIENT.is_closed:
            await _EPG_HTTP_CLIENT.aclose()
        try:
            from ponyo_source_manager.api import direct_parse as _dp
            if _dp._DIRECT_HTTP_CLIENT is not None and not _dp._DIRECT_HTTP_CLIENT.is_closed:
                await _dp._DIRECT_HTTP_CLIENT.aclose()
        except Exception:
            pass

app = FastAPI(lifespan=lifespan, title="Ponyo Children API")

SOURCES_DB = DATA_DIR / "sources.db"
APPROVED_JAR_DIR = DATA_DIR / "approved-assets" / "jar"
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
SUB_DIR = Path("/app/subscription")
DRPYS_DIR = Path("/app/drpys/js")
# host 上的 VIP 解析服务（可通过环境变量覆盖，支持共享内部鉴权头）
JX_PARSE_UPSTREAM = os.environ.get("JX_PARSE_UPSTREAM", "http://172.19.0.1:8001").rstrip("/")
JX_PARSE_TOKEN = os.environ.get("JX_PARSE_TOKEN", "").strip()
ENABLE_LOCAL_SUB_ENDPOINT = os.environ.get("ENABLE_LOCAL_SUB_ENDPOINT", "").strip() == "1"
MAX_DETAIL_BATCH_IDS = 50
ALLOWED_JX_HOST_SUFFIXES = (
    "v.qq.com",
    "iqiyi.com",
    "youku.com",
    "mgtv.com",
    "bilibili.com",
    "sohu.com",
    "le.com",
    "pptv.com",
    "1905.com",
    "ixigua.com",
    "douyin.com",
    "yangshipin.cn",
)
_REQ_LIB_RE = re.compile(
    r"""(?:(?:require|\$\.require|import)\s*\(\s*|import\s+[^'"\n]*?\s+from\s+)['"]\./([^'"\s]+?(?:\.js)?)['"]"""
)
_manifest_cache: dict = {"sig": None, "data": {}}


def _is_allowed_jx_url(url: str) -> bool:
    from urllib.parse import urlsplit

    try:
        parts = urlsplit(url)
        if parts.scheme.lower() not in ("http", "https") or not parts.hostname:
            return False
        host = parts.hostname.lower()
        if not any(host == s or host.endswith("." + s) for s in ALLOWED_JX_HOST_SUFFIXES):
            return False
        net.check_public_url(url, timeout=5.0)
        return True
    except Exception:
        return False


def _allowed_drpys_modules() -> set[str]:
    """仅允许下发当前已发布 ponyo.json 中 type=4 源引用的模块及其声明的 _lib.*.js 依赖。"""
    from urllib.parse import unquote, urlsplit

    ponyo_path = SUB_DIR / "ponyo.json"
    if not ponyo_path.is_file():
        return set()
    try:
        data = json.loads(ponyo_path.read_text(encoding="utf-8"))
    except Exception:
        return set()
    seeds: set[str] = set()
    for site in data.get("sites", []):
        if not isinstance(site, dict) or site.get("type") != 4:
            continue
        api = str(site.get("api") or "")
        path = urlsplit(api).path
        if "/api/" not in path:
            continue
        mod = _safe_module(unquote(path.split("/api/", 1)[1]))
        if mod:
            seeds.add(mod)
    allowed: set[str] = set()
    queue = list(seeds)
    while queue:
        mod = queue.pop()
        if mod in allowed:
            continue
        target = DRPYS_DIR / f"{mod}.js"
        if not target.is_file():
            continue
        allowed.add(mod)
        try:
            text = target.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        for rel in _REQ_LIB_RE.findall(text):
            dep = _safe_module(rel[:-3] if rel.endswith(".js") else rel)
            if dep and dep not in allowed:
                queue.append(dep)
    return allowed


def _get_drpys_manifest() -> dict[str, str]:
    ponyo_path = SUB_DIR / "ponyo.json"
    try:
        dir_mtime = DRPYS_DIR.stat().st_mtime_ns if DRPYS_DIR.is_dir() else 0
        sub_mtime = ponyo_path.stat().st_mtime_ns if ponyo_path.is_file() else 0
        files_sig = (
            tuple(
                (f.name, st.st_mtime_ns, st.st_size)
                for f in sorted(DRPYS_DIR.glob("*.js"))
                if (st := f.stat())
            )
            if DRPYS_DIR.is_dir()
            else ()
        )
    except OSError:
        return {}
    sig = (dir_mtime, sub_mtime, files_sig)
    if _manifest_cache["sig"] == sig:
        return _manifest_cache["data"]
    allowed = _allowed_drpys_modules()
    manifest: dict[str, str] = {}
    if DRPYS_DIR.is_dir() and allowed:
        for mod in sorted(allowed):
            f = DRPYS_DIR / f"{mod}.js"
            if f.is_file():
                manifest[mod] = hashlib.sha256(f.read_bytes()).hexdigest()
    _manifest_cache["sig"] = sig
    _manifest_cache["data"] = manifest
    return manifest


_health_cache: dict[str, Any] = {}


def _subscription_health() -> dict[str, Any]:
    target = SUB_DIR / "ponyo.json"
    if not target.is_file():
        return {"exists": False, "updated_at": None, "sites_count": 0}
    try:
        st = target.stat()
        sig = (st.st_mtime_ns, st.st_size)
        cached = _health_cache.get("subscription")
        if cached and cached.get("sig") == sig:
            return cached["data"]
        doc = json.loads(target.read_text(encoding="utf-8"))
        sites = doc.get("sites") if isinstance(doc, dict) else []
        data = {
            "exists": True,
            "updated_at": datetime.fromtimestamp(st.st_mtime, tz=timezone.utc).isoformat(),
            "sites_count": len(sites) if isinstance(sites, list) else 0,
        }
        _health_cache["subscription"] = {"sig": sig, "data": data}
        return data
    except Exception:
        return {"exists": True, "updated_at": None, "sites_count": 0}


def _spider_jar_health() -> dict[str, Any]:
    target = APPROVED_JAR_DIR / "spider.jar"
    if not target.is_file():
        return {"exists": False, "size_bytes": 0, "md5": None}
    try:
        st = target.stat()
        sig = (st.st_mtime_ns, st.st_size)
        cached = _health_cache.get("spider_jar")
        if cached and cached.get("sig") == sig:
            return cached["data"]
        md5_hex = hashlib.md5(target.read_bytes()).hexdigest()
        data = {
            "exists": True,
            "size_bytes": int(st.st_size),
            "md5": md5_hex,
        }
        _health_cache["spider_jar"] = {"sig": sig, "data": data}
        return data
    except Exception:
        return {"exists": True, "size_bytes": 0, "md5": None}


@app.get("/healthz")
async def healthz():
    sub, jar, manifest = await asyncio.gather(
        asyncio.to_thread(_subscription_health),
        asyncio.to_thread(_spider_jar_health),
        asyncio.to_thread(_get_drpys_manifest),
    )
    return {
        "status": "ok",
        "subscription": sub,
        "spider_jar": jar,
        "drpys_modules": len(manifest),
    }


@app.get("/quality")
async def quality(
    src: str = Query(..., max_length=200, description="客户端卡片 sourceKey"),
    title: str = Query(..., max_length=200, description="影片名 vod_name"),
):
    """搜索页海报右上角清晰度：返回该源对该片的实测清晰度（读已探测结果）。

    命中:   {"tier":"fhd","label":"1080P","width":1920,"height":1080,...}
    未命中: {"tier":null}（客户端不显示角标；实时探测回填由阶段2增强）
    """
    result = await asyncio.to_thread(query_quality, SOURCES_DB, src, title)
    return JSONResponse(result, headers={"Cache-Control": "no-store"})


@app.get("/ponyo.json")
async def ponyo_subscription():
    """TVBox 订阅发布（自有托管，无 CDN 缓存，发布即时生效）。"""
    target = SUB_DIR / "ponyo.json"
    if not target.is_file():
        raise HTTPException(status_code=404, detail="subscription not found")
    return FileResponse(
        target,
        media_type="application/json; charset=utf-8",
        headers={"Cache-Control": "no-store"},
    )



# ---------------------------------------------------------------------------
# 本地测试订阅：拉取线上 ponyo.json，把 "Ponyo解析" 的 URL 替换为本地
# /jx/parse，其余保持不变。用于 adb reverse 环境下验证直连解析链路，
# 避免线上订阅静默刷新把解析地址覆盖回 api.ponyo.fun。
# ---------------------------------------------------------------------------
_LOCAL_JX_URL = "http://127.0.0.1:8000/jx/parse?url="
_UPSTREAM_SUBSCRIPTION = "https://api.ponyo.fun/ponyo.json"


@app.get("/ponyo-local.json")
async def ponyo_local_subscription():
    """本地测试订阅：默认在生产关闭，仅显式开启 ENABLE_LOCAL_SUB_ENDPOINT=1 时可用。"""
    if not ENABLE_LOCAL_SUB_ENDPOINT:
        raise HTTPException(status_code=404, detail="not found")
    async with httpx.AsyncClient(timeout=15.0, trust_env=False) as client:
        resp = await client.get(_UPSTREAM_SUBSCRIPTION)
        resp.raise_for_status()
        data = resp.json()
    for p in data.get("parses", []):
        if p.get("type") == 1 and "api.ponyo.fun" in str(p.get("url", "")):
            p["url"] = _LOCAL_JX_URL
    return JSONResponse(
        data,
        headers={"Cache-Control": "no-store"},
    )
@app.get("/version.json")
async def app_version_manifest():
    """Android TV 客户端 OTA 版本检查清单（无 CDN 缓存，发布即时生效）。"""
    target = SUB_DIR / "version.json"
    if not target.is_file():
        raise HTTPException(status_code=404, detail="version manifest not found")
    return FileResponse(
        target,
        media_type="application/json; charset=utf-8",
        headers={"Cache-Control": "no-store"},
    )


_RELEASE_APK_RE = re.compile(r"^PonyoTV-[A-Za-z0-9._-]+\.apk$")


@app.get("/releases/{filename}")
async def download_release_apk(filename: str):
    """Android TV 客户端直连 APK 下载（自有托管，仅允许白名单命名 APK）。"""
    if not _RELEASE_APK_RE.match(filename):
        raise HTTPException(status_code=400, detail="invalid release filename")
    releases_root = (SUB_DIR / "releases").resolve()
    target = (releases_root / filename).resolve()
    if not target.is_relative_to(releases_root):
        raise HTTPException(status_code=400, detail="invalid path")
    if not target.is_file():
        raise HTTPException(status_code=404, detail="release not found")
    return FileResponse(
        target,
        media_type="application/vnd.android.package-archive",
        filename=filename,
        headers={"Cache-Control": "public, max-age=3600"},
    )


@app.get("/aggregated-live.m3u")
async def aggregated_live_m3u():
    """聚合直播 M3U（自有托管，无 CDN 缓存，发布即时生效）。"""
    target = SUB_DIR / "aggregated-live.m3u"
    if not target.is_file():
        raise HTTPException(status_code=404, detail="m3u not found")
    return FileResponse(
        target,
        media_type="application/vnd.apple.mpegurl; charset=utf-8",
        headers={"Cache-Control": "no-store"},
    )


_EPG_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_EPG_WATERMARK_RE = re.compile(r"\s*[-—]{1,2}\s*(?:免费使用|仅供测试|请勿商用|免费资源).*$")
_EPG_CACHE: dict[tuple[str, str], tuple[float, int, dict[str, Any]]] = {}
_EPG_LOCKS: dict[tuple[str, str], asyncio.Lock] = {}
_EPG_CACHE_MAX = 512
_EPG_TTL_OK_SECONDS = 600
_EPG_TTL_EMPTY_SECONDS = 60
_EPG_UPSTREAMS = (
    "http://epg.51zmt.top:8000/api/diyp/",
    "https://epg.112114.xyz/",
)
_EPG_HTTP_CLIENT: httpx.AsyncClient | None = None
_EPG_PLACEHOLDER_MARKERS = (
    "暂未提供节目预告",
    "精彩节目-暂未提供",
    "暂无节目预告",
    "暂无节目单",
    "暂无节目",
)
_EPG_UPSTREAM_FAILS: dict[str, int] = {}
_EPG_UPSTREAM_SKIP_UNTIL: dict[str, float] = {}
_EPG_CB_THRESHOLD = 3
_EPG_CB_COOLDOWN_S = 120.0
_EPG_CHANNEL_ALIASES: dict[str, tuple[str, ...]] = {
    "凤凰卫视": ("凤凰卫视", "凤凰卫视中文台", "凤凰中文"),
    "凤凰中文": ("凤凰中文", "凤凰卫视中文台", "凤凰卫视"),
    "北京纪实": ("北京纪实科教", "BRTV纪实科教", "北京纪实"),
    "北京纪实科教": ("北京纪实科教", "BRTV纪实科教", "北京纪实"),
    "CETV1": ("CETV1", "CETV-1"),
    "CETV2": ("CETV2", "CETV-2"),
    "CETV3": ("CETV3", "CETV-3"),
    "CETV4": ("CETV4", "CETV-4"),
}


def _get_epg_http_client() -> httpx.AsyncClient:
    global _EPG_HTTP_CLIENT
    if _EPG_HTTP_CLIENT is None or _EPG_HTTP_CLIENT.is_closed:
        _EPG_HTTP_CLIENT = httpx.AsyncClient(timeout=5.0, trust_env=False, follow_redirects=True)
    return _EPG_HTTP_CLIENT


def normalize_epg_channel_name(ch: str) -> str:
    raw = (ch or "").strip()
    if not raw:
        return ""
    compact = re.sub(r"\s+", "", raw)
    upper = compact.upper()
    if upper in ("CCTV5P", "CCTV-5P", "CCTV5+", "CCTV-5+"):
        return "CCTV5+"
    if upper in ("CCTV4K", "CCTV-4K"):
        return "CCTV4K"
    if upper.startswith("CCTV-"):
        compact = "CCTV" + upper[5:]
    compact = re.sub(r"(?i)(高清|超清|HD|FHD)$", "", compact).strip()
    return compact or raw


def _epg_query_candidates(ch: str) -> list[str]:
    norm = normalize_epg_channel_name(ch)
    if not norm:
        return []
    aliases = _EPG_CHANNEL_ALIASES.get(norm)
    if aliases:
        return list(dict.fromkeys(aliases))
    return [norm]


def _is_placeholder_epg_items(items: list[dict[str, Any]]) -> bool:
    if not items:
        return True
    meaningful = 0
    for item in items:
        if not isinstance(item, dict):
            continue
        title = clean_epg_program_title(str(item.get("title") or ""))
        if not title:
            continue
        if any(m in title for m in _EPG_PLACEHOLDER_MARKERS):
            continue
        meaningful += 1
    return meaningful == 0


def clean_epg_program_title(title: str) -> str:
    return _EPG_WATERMARK_RE.sub("", str(title or "")).strip()


def _sanitize_epg_payload(data: dict[str, Any]) -> dict[str, Any]:
    cleaned_items = []
    for item in data.get("epg_data") or []:
        if not isinstance(item, dict):
            continue
        copy_item = dict(item)
        if "title" in copy_item:
            copy_item["title"] = clean_epg_program_title(str(copy_item.get("title") or ""))
        if "desc" in copy_item and copy_item.get("desc"):
            copy_item["desc"] = clean_epg_program_title(str(copy_item.get("desc") or ""))
        cleaned_items.append(copy_item)
    out = dict(data)
    out["epg_data"] = cleaned_items
    return out


async def _fetch_epg_upstream(ch: str, date_str: str) -> dict[str, Any] | None:
    """按顺序查询上游 DIYP EPG 接口，过滤假占位节目单并支持别名回退与熔断。"""
    import time as _time
    client = _get_epg_http_client()
    candidates = _epg_query_candidates(ch)
    for base in _EPG_UPSTREAMS:
        now = _time.monotonic()
        if _EPG_UPSTREAM_SKIP_UNTIL.get(base, 0.0) > now:
            continue
        upstream_network_failed = False
        upstream_had_response = False
        for query_ch in candidates:
            params = {"ch": query_ch, "date": date_str}
            try:
                resp = await client.get(base, params=params, headers={"User-Agent": "PonyoTV/3.2"})
                if resp.status_code >= 500:
                    upstream_network_failed = True
                    continue
                if resp.status_code != 200:
                    upstream_had_response = True
                    continue
                upstream_had_response = True
                data = resp.json()
                if (
                    isinstance(data, dict)
                    and isinstance(data.get("epg_data"), list)
                    and data["epg_data"]
                    and not _is_placeholder_epg_items(data["epg_data"])
                ):
                    _EPG_UPSTREAM_FAILS[base] = 0
                    return _sanitize_epg_payload(data)
            except Exception:
                upstream_network_failed = True
                continue
        if upstream_had_response:
            _EPG_UPSTREAM_FAILS[base] = 0
        elif upstream_network_failed:
            fails = _EPG_UPSTREAM_FAILS.get(base, 0) + 1
            _EPG_UPSTREAM_FAILS[base] = fails
            if fails >= _EPG_CB_THRESHOLD:
                _EPG_UPSTREAM_SKIP_UNTIL[base] = _time.monotonic() + _EPG_CB_COOLDOWN_S
    return None


@app.get("/epg")
async def epg_diyp_proxy(ch: str = "", date: str = ""):
    """HTTPS 缓存 EPG 代理（DIYP 格式，水印清洗、别名归一化、singleflight 与 stale 兜底）。"""
    import time as _time
    from datetime import datetime as _dt
    from zoneinfo import ZoneInfo as _ZoneInfo

    channel = normalize_epg_channel_name((ch or "").strip()[:64])
    date_str = (date or "").strip()
    if not _EPG_DATE_RE.match(date_str):
        date_str = _dt.now(_ZoneInfo("Asia/Shanghai")).strftime("%Y-%m-%d")
    if not channel:
        return JSONResponse(
            {"channel_name": "", "date": date_str, "epg_data": []},
            headers={"Cache-Control": "public, max-age=60"},
        )

    cache_key = (channel, date_str)
    now = _time.monotonic()
    cached = _EPG_CACHE.get(cache_key)
    if cached is not None and cached[0] > now:
        return JSONResponse(
            cached[2],
            headers={"Cache-Control": f"public, max-age={cached[1]}"},
        )

    lock = _EPG_LOCKS.setdefault(cache_key, asyncio.Lock())
    async with lock:
        now = _time.monotonic()
        cached = _EPG_CACHE.get(cache_key)
        if cached is not None and cached[0] > now:
            return JSONResponse(
                cached[2],
                headers={"Cache-Control": f"public, max-age={cached[1]}"},
            )
        payload = await _fetch_epg_upstream(channel, date_str)
        if payload is not None:
            ttl = _EPG_TTL_OK_SECONDS
        elif cached is not None and cached[2].get("epg_data"):
            # Stale-while-error: preserve last non-empty EPG payload on transient upstream failure
            payload = cached[2]
            ttl = _EPG_TTL_EMPTY_SECONDS
        else:
            payload = {"channel_name": channel, "date": date_str, "epg_data": []}
            ttl = _EPG_TTL_EMPTY_SECONDS

        if len(_EPG_CACHE) >= _EPG_CACHE_MAX:
            expired = [k for k, v in _EPG_CACHE.items() if v[0] <= now]
            for k in expired:
                _EPG_CACHE.pop(k, None)
                lk = _EPG_LOCKS.get(k)
                if lk is not None and not lk.locked():
                    _EPG_LOCKS.pop(k, None)
            if len(_EPG_CACHE) >= _EPG_CACHE_MAX:
                evict = next(iter(_EPG_CACHE))
                _EPG_CACHE.pop(evict, None)
                lk = _EPG_LOCKS.get(evict)
                if lk is not None and not lk.locked():
                    _EPG_LOCKS.pop(evict, None)
        _EPG_CACHE[cache_key] = (now + ttl, ttl, payload)
    return JSONResponse(
        payload,
        headers={"Cache-Control": f"public, max-age={ttl}"},
    )


# 静态文件路由：serve subscription/libs/ 下的依赖文件（js/json 等）
@app.get("/libs/{file_path:path}")
async def serve_lib_file(file_path: str):
    """Serve static dependency files under subscription/libs/."""
    # 安全校验：禁止路径穿越及符号链接逃逸
    if ".." in file_path or "\\" in file_path or file_path.startswith("/") or "\x00" in file_path:
        raise HTTPException(status_code=400, detail="invalid path")
    libs_root = (SUB_DIR / "libs").resolve()
    target = (libs_root / file_path).resolve()
    if not target.is_relative_to(libs_root):
        raise HTTPException(status_code=400, detail="invalid path")
    if not target.is_file():
        raise HTTPException(status_code=404, detail="file not found")
    # 根据扩展名设置 media_type
    suffix = target.suffix.lower()
    media_types = {
        ".js": "application/javascript; charset=utf-8",
        ".json": "application/json; charset=utf-8",
        ".py": "text/plain; charset=utf-8",
        ".txt": "text/plain; charset=utf-8",
    }
    media_type = media_types.get(suffix, "application/octet-stream")
    return FileResponse(
        target,
        media_type=media_type,
        headers={"Cache-Control": "public, max-age=300"},
    )

def _safe_module(name: str) -> str:
    """drpy 规则模块名校验：仅允许普通文件名，禁止路径穿越/隐藏名。"""
    if not isinstance(name, str):
        return ""
    name = name.strip()
    if not name or "/" in name or "\\" in name or ".." in name or name.startswith("."):
        return ""
    return name


@app.get("/drpys/manifest")
async def drpys_manifest():
    """drpy 规则清单：{module: sha256}，仅返回当前发布 ponyo.json 白名单模块及其依赖。"""
    manifest = await asyncio.to_thread(_get_drpys_manifest)
    return JSONResponse(manifest, headers={"Cache-Control": "no-store"})


@app.get("/drpys/rule")
async def drpys_rule(
    name: str = Query(...),
    v: str | None = Query(None, max_length=32),
):
    """返回单个已授权的 drpy 规则 JS 源文件；支持可选 v=<sha前缀> 避免 CDN 缓存时间差。"""
    module = _safe_module(name)
    if not module:
        raise HTTPException(status_code=404, detail="rule not found")
    manifest = await asyncio.to_thread(_get_drpys_manifest)
    if module not in manifest:
        raise HTTPException(status_code=404, detail="rule not found")
    root = DRPYS_DIR.resolve()
    target = (root / f"{module}.js").resolve()
    if not target.is_relative_to(root) or not target.is_file():
        raise HTTPException(status_code=404, detail="rule not found")
    expected_sha = manifest[module]
    cache_control = "public, max-age=300"
    if v and not expected_sha.lower().startswith(v.strip().lower()):
        cache_control = "no-cache"
    return FileResponse(
        target,
        media_type="application/javascript; charset=utf-8",
        headers={
            "Cache-Control": cache_control,
            "ETag": f'"{expected_sha}"',
        },
    )


@app.get("/drpys/rule/{module_file}")
async def drpys_rule_path_alias(
    module_file: str,
    v: str | None = Query(None, max_length=32),
):
    """路径别名：兼容 /drpys/rule/{module}.js，避免历史订阅路径 404。"""
    raw_name = module_file[:-3] if module_file.endswith(".js") else module_file
    return await drpys_rule(name=raw_name, v=v)


_JX_RATE_BUCKETS: dict[str, list[float]] = {}
_JX_RATE_WINDOW_S = 60.0


_JX_RATE_MAX_BUCKETS = 4096


def _check_jx_rate_limit(client_ip: str, *, now: float | None = None, limit: int | None = None) -> bool:
    """Sliding-window per-IP rate limiter for /jx/parse. Returns True when allowed."""
    import time as _time
    max_req = int(os.environ.get("JX_RATE_LIMIT_PER_MIN", "30")) if limit is None else int(limit)
    if max_req <= 0 or client_ip == "testclient":
        return True
    ts = _time.monotonic() if now is None else now
    cutoff = ts - _JX_RATE_WINDOW_S
    if len(_JX_RATE_BUCKETS) > 1024:
        stale = [k for k, v in _JX_RATE_BUCKETS.items() if not v or v[-1] < cutoff]
        for k in stale:
            _JX_RATE_BUCKETS.pop(k, None)
    while len(_JX_RATE_BUCKETS) >= _JX_RATE_MAX_BUCKETS and client_ip not in _JX_RATE_BUCKETS:
        oldest_k = min(_JX_RATE_BUCKETS, key=lambda k: _JX_RATE_BUCKETS[k][-1] if _JX_RATE_BUCKETS[k] else 0.0)
        _JX_RATE_BUCKETS.pop(oldest_k, None)
    bucket = [t for t in _JX_RATE_BUCKETS.get(client_ip, []) if t > cutoff]
    if len(bucket) >= max_req:
        _JX_RATE_BUCKETS[client_ip] = bucket
        return False
    bucket.append(ts)
    _JX_RATE_BUCKETS[client_ip] = bucket
    return True


import ipaddress as _ipaddress

_TRUSTED_PROXY_NETS = (
    _ipaddress.ip_network("127.0.0.0/8"),
    _ipaddress.ip_network("::1/128"),
    _ipaddress.ip_network("10.0.0.0/8"),
    _ipaddress.ip_network("172.16.0.0/12"),
    _ipaddress.ip_network("192.168.0.0/16"),
)


def _is_trusted_proxy_ip(peer: str) -> bool:
    if not peer:
        return False
    try:
        addr = _ipaddress.ip_address(peer.strip("[]"))
    except ValueError:
        return False
    return any(addr in net_obj for net_obj in _TRUSTED_PROXY_NETS)


def _extract_client_ip(request: Request) -> str:
    peer = (request.client.host if request.client else "").strip()
    if _is_trusted_proxy_ip(peer):
        real_ip = request.headers.get("x-real-ip", "").strip()
        if real_ip:
            return real_ip
        xff = request.headers.get("x-forwarded-for", "").strip()
        if xff:
            return xff.rsplit(",", 1)[-1].strip()
    return peer or "unknown"


@app.get("/jx/parse")
async def jx_parse_proxy(
    request: Request,
    url: str = Query(..., max_length=2000),
    # ---- 无损云直连新增参数（旧版 App 不传 -> 自动走旧路径，向后兼容）----
    title: str = Query(None, max_length=200, description="片名 mVodInfo.name"),
    ep: str = Query(None, max_length=100, description="集名 vs.name，如 第01集"),
    ep_index: int = Query(None, ge=0, le=9999, description="集序号，从 1 开始"),
    lang: str = Query(None, max_length=20, description="语言标记（App 端从片名提取，如 普通话/英文/粤语）"),
    flag: str = Query(None, max_length=40, description="平台标识（如 qq/iqiyi/youku/mgtv）"),
):
    """VIP 解析入口（双模式）：
    1. 带 title -> 无损云直连：搜采集站拿 m3u8（主力，稳定）
    2. 直连 miss / 未带 title -> 回退 host:8001 Playwright 出流（兜底）
    """
    client_ip = _extract_client_ip(request)
    if not _check_jx_rate_limit(client_ip):
        return JSONResponse(
            {"url": "", "error": "rate-limited"},
            status_code=429,
            headers={"Cache-Control": "no-store", "Retry-After": "10"},
        )
    # ---- 模式 1：无损云直连 ----
    if title:
        direct = await direct_resolve(title, ep, ep_index, lang=lang)
        if direct:
            return JSONResponse(direct, headers={"Cache-Control": "no-store"})
        # 直连 miss：继续往下走 Playwright 兜底（日志留痕便于排查命中率）
        print(f"[jx/direct] miss: title={title!r} ep={ep!r} ep_index={ep_index}")

    # ---- 模式 2：旧 Playwright 路径（严格域名白名单 + SSRF 校验 + 内部 Token）----
    if not await asyncio.to_thread(_is_allowed_jx_url, url):
        raise HTTPException(status_code=400, detail="unsupported or disallowed url")
    req_headers = {"X-Ponyo-Internal-Token": JX_PARSE_TOKEN} if JX_PARSE_TOKEN else {}
    jx_params: dict[str, str] = {"url": url}
    if flag:
        jx_params["flag"] = flag
    try:
        client = _HTTP_CLIENT
        if client is not None:
            r = await client.get(
                f"{JX_PARSE_UPSTREAM}/jx/parse",
                params=jx_params,
                headers=req_headers,
                timeout=60.0,
            )
        else:
            async with httpx.AsyncClient(timeout=60.0, trust_env=False) as tmp_client:
                r = await tmp_client.get(
                    f"{JX_PARSE_UPSTREAM}/jx/parse",
                    params=jx_params,
                    headers=req_headers,
                )
        return JSONResponse(r.json(), headers={"Cache-Control": "no-store"})
    except Exception:
        return JSONResponse(
            {"url": "", "error": "upstream-unavailable"},
            headers={"Cache-Control": "no-store"},
        )


def resolve_approved_jar(
    sha256: str,
    *,
    db_path: str | Path | None = None,
    asset_dir: str | Path | None = None,
    now: str | None = None,
) -> Path | None:
    """Return a materialized JAR only while its exact SHA remains approved."""
    sha256 = sha256.lower()
    if not SHA256_RE.fullmatch(sha256):
        return None
    db_path = Path(db_path) if db_path is not None else SOURCES_DB
    asset_dir = Path(asset_dir) if asset_dir is not None else APPROVED_JAR_DIR
    now = now or datetime.now(timezone.utc).isoformat()
    try:
        con = db_connect(db_path, readonly=True)
        row = con.execute(
            "SELECT 1 FROM dependency_asset_approval "
            "WHERE content_sha256=? AND asset_type='jar' AND status='approved' "
            "AND expires_at IS NOT NULL AND expires_at>?",
            (sha256, now),
        ).fetchone()
        con.close()
    except sqlite3.Error:
        return None
    if row is None:
        return None
    target = Path(asset_dir) / f"{sha256}.jar"
    return target if target.is_file() else None


_POSTER_CACHE: dict[str, tuple[float, str]] = {}
_POSTER_INFLIGHT: dict[str, asyncio.Task] = {}
_POSTER_CACHE_TTL_OK = 7 * 86400.0
_POSTER_CACHE_TTL_MISS = 3600.0
_POSTER_NOISE_TAIL_RE = re.compile(
    r"[\s·\-_/]+(?:4k|2k|1080p|720p|uhd|fhd|hd中字|bd中字|hd|bd|ts|tc|cam|"
    r"中字|国语版?|粤语版?|普通话版?|英文版?|英语版?|原声版?|无删减|未删减|修复版|重映版|加长版)\s*$",
    re.I,
)
_POSTER_BRACKET_RE = re.compile(r"[\[【（(][^\]】）)]*[\]】）)]")


def _clean_poster_title(raw: str) -> str:
    """Clean CMS noise (brackets, year, quality/language suffixes) before Douban lookup."""
    s = str(raw or "").strip()
    if not s or s == "未命名内容":
        return ""
    s = _POSTER_BRACKET_RE.sub(" ", s)
    s = re.sub(r"\s+", " ", s).strip()
    for _ in range(3):
        nxt = _POSTER_NOISE_TAIL_RE.sub("", s).strip()
        if nxt == s:
            break
        s = nxt
    s = re.sub(r"\s+(?:19|20)\d{2}\s*$", "", s).strip()
    return s if len(s) >= 2 else ""


async def _fetch_douban_poster(clean_title: str) -> str:
    import time as _time
    from urllib.parse import urlsplit as _urlsplit

    poster_url = ""
    try:
        client = _get_epg_http_client()
        resp = await client.get(
            "https://movie.douban.com/j/subject_suggest",
            params={"q": clean_title},
            headers={
                "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0 Safari/537.36",
                "Referer": "https://movie.douban.com/",
            },
            timeout=5.0,
        )
        if resp.status_code == 200:
            items = resp.json()
            if isinstance(items, list) and items:
                raw_img = str((items[0] or {}).get("img") or "").strip()
                host = (_urlsplit(raw_img).hostname or "").lower()
                if raw_img.startswith("https://") and (host == "doubanio.com" or host.endswith(".doubanio.com")):
                    poster_url = raw_img.replace("/s_ratio_poster/", "/l_ratio_poster/")
    except Exception:
        poster_url = ""
    now = _time.monotonic()
    if len(_POSTER_CACHE) > 2048:
        expired = [k for k, (exp, _) in _POSTER_CACHE.items() if exp <= now]
        for k in expired:
            _POSTER_CACHE.pop(k, None)
        while len(_POSTER_CACHE) > 1800:
            oldest_k = min(_POSTER_CACHE, key=lambda k: _POSTER_CACHE[k][0])
            _POSTER_CACHE.pop(oldest_k, None)
    ttl = _POSTER_CACHE_TTL_OK if poster_url else _POSTER_CACHE_TTL_MISS
    _POSTER_CACHE[clean_title] = (now + ttl, poster_url)
    return poster_url


@app.get("/poster")
async def hd_poster_lookup(
    title: str = Query(..., max_length=120),
    fallback: str = Query("", max_length=1000),
):
    """查询豆瓣高清竖版海报 URL（标题清洗 + singleflight + 7 天内存缓存），缺失时返回 fallback。"""
    import time as _time

    clean_title = _clean_poster_title(title)
    if not clean_title:
        return JSONResponse({"poster": fallback, "source": "fallback"})
    now = _time.monotonic()
    hit = _POSTER_CACHE.get(clean_title)
    if hit is not None and hit[0] > now:
        return JSONResponse(
            {"poster": hit[1] or fallback, "source": "cache" if hit[1] else "fallback"},
            headers={"Cache-Control": "public, max-age=86400"},
        )
    task = _POSTER_INFLIGHT.get(clean_title)
    is_owner = False
    if task is None or task.done():
        task = asyncio.create_task(_fetch_douban_poster(clean_title))
        _POSTER_INFLIGHT[clean_title] = task
        is_owner = True
    try:
        poster_url = await asyncio.shield(task)
    finally:
        if is_owner and _POSTER_INFLIGHT.get(clean_title) is task:
            _POSTER_INFLIGHT.pop(clean_title, None)
    return JSONResponse(
        {"poster": poster_url or fallback, "source": "douban" if poster_url else "fallback"},
        headers={"Cache-Control": f"public, max-age={86400 if poster_url else 600}"},
    )


@app.get("/assets/tv-logos/{filename}")
async def serve_tv_logo(filename: str):
    """Serve self-hosted verified PNG TV channel logos."""
    if not filename or ".." in filename or "/" in filename or "\\" in filename or "\x00" in filename:
        raise HTTPException(status_code=400, detail="invalid filename")
    if not filename.lower().endswith(".png"):
        raise HTTPException(status_code=404, detail="logo not found")
    base = (SUB_DIR / "assets" / "tv-logos").resolve()
    target = (base / filename).resolve()
    if not target.is_relative_to(base) or not target.is_file():
        raise HTTPException(status_code=404, detail="logo not found")
    return FileResponse(
        target,
        media_type="image/png",
        headers={
            "Cache-Control": "public, max-age=86400",
            "CDN-Cache-Control": "public, max-age=86400",
            "Cloudflare-CDN-Cache-Control": "public, max-age=86400",
            "X-Content-Type-Options": "nosniff",
        },
    )


@app.get("/assets/jar/spider.jar")
async def self_hosted_spider_jar():
    """Serve the verified self-hosted spider.jar without altering SHA256 approval rules."""
    base = APPROVED_JAR_DIR.resolve()
    target = (base / "spider.jar").resolve()
    if not target.is_relative_to(base) or not target.is_file():
        raise HTTPException(status_code=404, detail="spider.jar not staged")
    return FileResponse(
        target,
        media_type="application/java-archive",
        filename="spider.jar",
        headers={
            "Cache-Control": "public, max-age=3600",
            "CDN-Cache-Control": "public, max-age=3600",
            "Cloudflare-CDN-Cache-Control": "public, max-age=3600",
            "X-Content-Type-Options": "nosniff",
        },
    )


@app.get("/assets/jar/{sha256}.jar")
async def approved_jar(sha256: str):
    target = await asyncio.to_thread(resolve_approved_jar, sha256)
    if target is None:
        raise HTTPException(status_code=404, detail="approved asset not found")
    return FileResponse(
        target,
        media_type="application/java-archive",
        filename=f"{sha256}.jar",
        headers={
            "Cache-Control": "public, max-age=300",
            "CDN-Cache-Control": "public, max-age=300",
            "Cloudflare-CDN-Cache-Control": "public, max-age=300",
            "ETag": f'"{sha256}"',
            "X-Content-Type-Options": "nosniff",
        },
    )


# 点播时最多把多少集解析成直链（m3u8/mp4）。
# 动漫豆单部可达 50+ 集 × 5 条线路；全量 playurl 会再次把详情拖到 40s+。
MAX_PLAYURL_RESOLVE = 24
# 只解析第一条线路，避免多线路把次数打满
MAX_PLAY_LINES = 1


def _is_media_url(url: str) -> bool:
    """判断是否已经是播放器可直接打开的媒体地址。网页站不算可播。"""
    return is_playable_media_url(url)


async def _fetch_maccms_json(url: str) -> dict | None:
    """异步拉取 MacCMS JSON。失败返回 None，不抛到点播主循环外。"""
    try:
        await asyncio.to_thread(net.check_public_url, url, 10.0)
        client = _HTTP_CLIENT
        if client is not None:
            r = await client.get(url, headers={"User-Agent": "ponyo-children"}, timeout=20.0, follow_redirects=False)
            r.raise_for_status()
            data = r.json()
            return data if isinstance(data, dict) else None
        async with httpx.AsyncClient(timeout=20.0, follow_redirects=False, trust_env=False) as tmp_client:
            r = await tmp_client.get(url, headers={"User-Agent": "ponyo-children"})
            r.raise_for_status()
            data = r.json()
            return data if isinstance(data, dict) else None
    except Exception:
        return None


async def _resolve_maccms_detail(endpoint: str, source_id: str) -> dict:
    """点播 MacCMS：直接请求 ac=detail&ids=，不走 drpy。

    只把真实 m3u8/mp4/flv 交给 App；网页、空地址、整条线路无效时
    vod_play_url 为空，不生成假线路。
    """
    empty = {"vod_play_from": "儿童专线", "vod_play_url": ""}
    if not endpoint or not source_id:
        return empty
    url = _maccms_request_url(endpoint, ac="detail", ids=str(source_id))
    doc = await _fetch_maccms_json(url)
    if not isinstance(doc, dict):
        return empty
    lst = doc.get("list") or []
    if not lst or not isinstance(lst[0], dict):
        return empty
    play_from, play_url = maccms_play_fields(
        lst[0], max_lines=MAX_PLAY_LINES, max_eps=MAX_PLAYURL_RESOLVE
    )
    return {
        "vod_play_from": play_from if play_url else "儿童专线",
        "vod_play_url": play_url,
    }


def _episodes_from_detail(detail: dict) -> list[dict]:
    """从 MacCMS 详情的 vod_play_from / vod_play_url 拆出选集。"""
    if not isinstance(detail, dict):
        return []
    play_from = str(detail.get("vod_play_from") or "")
    play_url = str(detail.get("vod_play_url") or "")
    if not play_url:
        return []
    line_names = [x for x in play_from.split("$$$") if x] or ["儿童专线"]
    url_lines = play_url.split("$$$")
    episodes: list[dict] = []
    for idx, url_line in enumerate(url_lines):
        line_name = line_names[idx] if idx < len(line_names) else f"线路{idx + 1}"
        for ep in url_line.split("#"):
            if "$" not in ep:
                continue
            name, url = ep.split("$", 1)
            name, url = name.strip(), url.strip()
            if name and url:
                episodes.append({
                    "name": name,
                    "line": line_name,
                    "url": url,
                    "flag": url,
                })
    return episodes


def _pick_line_episodes(episodes: list[dict]) -> tuple[str, list[dict]]:
    """只保留前 MAX_PLAY_LINES 条线路，并截断到 MAX_PLAYURL_RESOLVE 集。"""
    if not episodes:
        return "儿童专线", []
    lines: list[str] = []
    grouped: dict[str, list[dict]] = {}
    for ep in episodes:
        line = str(ep.get("line") or "").strip() or "儿童专线"
        if line not in grouped:
            lines.append(line)
            grouped[line] = []
        grouped[line].append(ep)
    chosen_lines = lines[:MAX_PLAY_LINES] or ["儿童专线"]
    picked: list[dict] = []
    for line in chosen_lines:
        picked.extend(grouped.get(line, []))
    return chosen_lines[0], picked[:MAX_PLAYURL_RESOLVE]


# 分类必须与 children_aggregate.CATEGORY_KEYWORDS 的顺序一致（type_id 1..6），
# 「热门推荐」= t=0，表示全量列表（不按分类过滤）。
CATEGORIES = [
    {"type_id": "0", "type_name": "热门推荐"},
    {"type_id": "1", "type_name": "学龄前"},
    {"type_id": "2", "type_name": "国产动画"},
    {"type_id": "3", "type_name": "经典动画"},
    {"type_id": "4", "type_name": "少儿英语"},
    {"type_id": "5", "type_name": "动画电影"},
    {"type_id": "6", "type_name": "科普启蒙"},
]
# App 分类页每次拉 20 条；必须按 pg 翻页，否则缓存再多也只显示第一页。
PAGE_SIZE = 20


def _get_db():
    con = db_connect(DATA_DIR / "children_cache.db")
    con.row_factory = sqlite3.Row
    return con


def _page_int(pg: Optional[str]) -> int:
    """把 App 传来的 pg 转成从 1 开始的页码。"""
    try:
        n = int(pg or "1")
    except (TypeError, ValueError):
        n = 1
    return n if n >= 1 else 1


def _query_video_page(con, t: Optional[str], wd: Optional[str], pg: Optional[str]) -> dict:
    """按分类/搜索词分页返回列表。pagecount 按总数计算，App 才能继续翻页。"""
    page = _page_int(pg)
    where = "WHERE 1=1"
    params: list = []
    if t and t != "0":
        where += " AND type_id=?"
        params.append(t)
    if wd:
        escaped_wd = wd.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        where += " AND name LIKE ? ESCAPE '\\'"
        params.append(f"%{escaped_wd}%")
    total = con.execute(f"SELECT COUNT(*) FROM videos {where}", params).fetchone()[0]
    offset = (page - 1) * PAGE_SIZE
    rows = con.execute(
        f"SELECT * FROM videos {where} ORDER BY rowid LIMIT ? OFFSET ?",
        [*params, PAGE_SIZE, offset],
    ).fetchall()
    result_list = [
        {
            "vod_id": r["id"],
            "vod_name": r["name"],
            "vod_pic": r["pic"],
            "vod_remarks": r["latest"],
        }
        for r in rows
    ]
    pagecount = max(1, (int(total) + PAGE_SIZE - 1) // PAGE_SIZE)
    return {
        "page": page,
        "pagecount": pagecount,
        "limit": PAGE_SIZE,
        "total": int(total),
        "list": result_list,
    }


@app.get("/api.php/provide/vod/")
async def provide_vod(
    ac: Optional[str] = Query(None),
    t: Optional[str] = Query(None),
    pg: Optional[str] = Query("1"),
    wd: Optional[str] = Query(None),
    ids: Optional[str] = Query(None),
):

    def _load_home_list() -> list[dict]:
        con = _get_db()
        try:
            rows = con.execute(
                "SELECT id, name, pic, latest FROM videos ORDER BY rowid LIMIT 20"
            ).fetchall()
            return [
                {
                    "vod_id": r["id"],
                    "vod_name": r["name"],
                    "vod_pic": r["pic"],
                    "vod_remarks": r["latest"],
                }
                for r in rows
            ]
        finally:
            con.close()

    def _query_page_sync(cat_t: Optional[str], query_wd: Optional[str], page_pg: Optional[str]) -> dict:
        con = _get_db()
        try:
            return _query_video_page(con, cat_t, query_wd, page_pg)
        finally:
            con.close()

    def _load_rows_by_ids(id_list: list[str]) -> list[dict]:
        con = _get_db()
        try:
            placeholders = ",".join("?" * len(id_list))
            rows = con.execute(
                f"SELECT * FROM videos WHERE id IN ({placeholders})", id_list
            ).fetchall()
            return [dict(r) for r in rows]
        finally:
            con.close()

    if ac == "list":
        home_list = await asyncio.to_thread(_load_home_list)
        return JSONResponse({"class": CATEGORIES, "list": home_list})

    if ac == "detail" or ids:
        if not ids and t:
            return JSONResponse(await asyncio.to_thread(_query_page_sync, t, None, pg))
        if not ids:
            return JSONResponse({"list": []})
        id_list = [x.strip() for x in ids.split(",") if x.strip()][:MAX_DETAIL_BATCH_IDS]
        if not id_list:
            return JSONResponse({"list": []})

        rows = await asyncio.to_thread(_load_rows_by_ids, id_list)
        if len(id_list) > 1:
            batch_list = [
                {
                    "vod_id": r["id"],
                    "vod_name": r["name"],
                    "vod_pic": r["pic"],
                    "type_name": "儿童",
                    "vod_remarks": r["latest"],
                    "vod_play_from": "儿童专线",
                    "vod_play_url": "",
                }
                for r in rows
            ]
            return JSONResponse({"list": batch_list})

        # 点播详情(ids 单个)：DB 连接已关闭，下面异步 I/O 不再持有 SQLite 连接
        loop = asyncio.get_event_loop()
        result_list = []
        for row_dict in rows:
            from ponyo_source_manager.probes.drpy_runner import (
                run_drpy_detail,
                run_drpy_episode,
                run_drpy_playurl,
            )

            rule_path = row_dict.get("api") or row_dict.get("ext") or ""
            if not rule_path:
                continue

            if is_maccms_endpoint(row_dict.get("api") or "", row_dict.get("ext") or ""):
                play = await _resolve_maccms_detail(
                    row_dict.get("api") or "", row_dict["source_id"]
                )
                result_list.append({
                    "vod_id": row_dict["id"],
                    "vod_name": row_dict["name"],
                    "vod_pic": row_dict["pic"],
                    "type_name": "儿童",
                    "vod_remarks": row_dict["latest"],
                    "vod_play_from": play["vod_play_from"],
                    "vod_play_url": play["vod_play_url"],
                })
                continue

            detail_res = await loop.run_in_executor(
                _DRPY_EXECUTOR, run_drpy_detail, rule_path, row_dict["source_id"]
            )
            episodes = _episodes_from_detail(
                detail_res.get("detail") if isinstance(detail_res, dict) else None
            )
            if not episodes:
                ep_res = await loop.run_in_executor(
                    _DRPY_EXECUTOR, run_drpy_episode, rule_path, row_dict["source_id"]
                )
                if ep_res.get("success") and ep_res.get("episodes"):
                    episodes = ep_res["episodes"]

            vod_play_from, picked = _pick_line_episodes(episodes)
            vod_play_url = ""

            def _encode_episode_token(line: str, play: str) -> str:
                import base64
                import json as _json

                # If play is already a valid base64url JSON {flag, play} token, keep it as-is.
                try:
                    padded = play + "=" * (-len(play) % 4)
                    decoded = _json.loads(base64.urlsafe_b64decode(padded.encode("ascii")).decode("utf-8"))
                    if isinstance(decoded, dict) and decoded.get("flag") and decoded.get("play"):
                        return play
                except Exception:
                    pass
                payload = _json.dumps(
                    {"flag": str(line or "儿童专线"), "play": str(play)},
                    ensure_ascii=False,
                    separators=(",", ":"),
                ).encode("utf-8")
                return base64.urlsafe_b64encode(payload).rstrip(b"=").decode("ascii")

            async def _resolve_episode(ep):
                title = ep.get("name", ep.get("title", ""))
                line = str(ep.get("line") or vod_play_from or "儿童专线").strip() or "儿童专线"
                flag = ep.get("url", ep.get("flag", ""))
                if not (title and flag):
                    return None
                flag_str = str(flag).strip()
                if _is_media_url(flag_str):
                    return f"{title}${flag_str}"
                token = _encode_episode_token(line, flag_str)
                playurl_res = await loop.run_in_executor(
                    _DRPY_EXECUTOR, run_drpy_playurl, rule_path, token
                )
                play_url = ""
                if playurl_res.get("success"):
                    play_url = str(playurl_res.get("play_url") or "")
                if _is_media_url(play_url):
                    return f"{title}${play_url}"
                return None

            if picked:
                tasks = [asyncio.create_task(_resolve_episode(ep)) for ep in picked]
                done, pending = await asyncio.wait(tasks, timeout=20.0)
                if pending:
                    for t in pending:
                        t.cancel()
                    await asyncio.gather(*pending, return_exceptions=True)
                ep_results = []
                for t in tasks:
                    if t in done and not t.cancelled():
                        try:
                            ep_results.append(t.result())
                        except Exception:
                            pass
                episodes_str_list = [e for e in ep_results if isinstance(e, str) and e]
                if episodes_str_list:
                    vod_play_url = "#".join(episodes_str_list)
                else:
                    vod_play_from = "儿童专线"

            result_list.append({
                "vod_id": row_dict["id"],
                "vod_name": row_dict["name"],
                "vod_pic": row_dict["pic"],
                "type_name": "儿童",
                "vod_remarks": row_dict["latest"],
                "vod_play_from": vod_play_from if vod_play_url else "儿童专线",
                "vod_play_url": vod_play_url,
            })
        return JSONResponse({"list": result_list})

    if ac == "videolist" or wd or t:
        return JSONResponse(await asyncio.to_thread(_query_page_sync, t, wd, pg))

    return JSONResponse({"list": []})


if __name__ == "__main__":
    uvicorn.run(app, host="0.0.0.0", port=8080)
