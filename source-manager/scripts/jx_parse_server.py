#!/usr/bin/env python3
"""VIP 解析服务（server 端 Playwright 桌面 Chromium 出流兜底）。

- 监听 0.0.0.0:8001，提供 GET /jx/parse?url=<vip_url>
- 用无头 Chromium 并行加载多个 type-0 解析器 iframe，拦截真实 m3u8 响应
- 返回 {"url": "<m3u8>"}（App 端作为 type=1 JSON 解析器接入，走 OkHttp 直连，
  绕开 App 内 WebView 的手机 UA / WASM 限制）
- 结果缓存（默认 30min），失败也短缓存避免风暴

独立于 children-api 容器运行（host .venv + host chromium）。
children-api 通过 172.19.0.1:8001 反向代理到本服务。
"""
from __future__ import annotations

import asyncio
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import quote, urlsplit

import uvicorn
from fastapi import FastAPI, Header, Query
from fastapi.responses import JSONResponse

# 独立脚本启动时也要能 import 仓库内的 HLS 时长探测
_SRC = Path(__file__).resolve().parents[1] / "src"
if str(_SRC) not in sys.path:
    sys.path.insert(0, str(_SRC))

CHROME_BIN = Path("/opt/ponyo-source-manager/chromium/chrome-linux/chrome")
TOP_PARSERS = Path("/opt/ponyo-source-manager/data/top-parsers.json")

# type-0 解析器（云解析/爱豆/咸鱼/虾米/全看），按出流成功率排序
FALLBACK_PARSERS = [
    "https://jx.yparse.com/index.php?url=",   # 云解析：mgtv/qiyi 稳定
    "https://jx.aidouer.net/?url=",           # 爱豆：qq
    "https://jx.xyflv.cc/?url=",              # 咸鱼：mgtv
    "https://jx.xmflv.com/?url=",             # 虾米
    "https://jx.quankan.app/?url=",           # 全看
]

M3U8_RE = re.compile(r"\.(m3u8|mp4|ts)(\?|$)", re.I)
BAD_RE = re.compile(r"404|not found|error|m1907\.top/.*?/video\.mp4", re.I)
_MIN_DIRECT_MEDIA_BYTES = 65536

def norm_flag(flag: str) -> str:
    """平台 flag 别名归一化：drpyS 返回中文站名（优酷/腾讯/芒果/爱奇艺，可能带空格/后缀），
    统一回英文 key：qq/mgtv/qiyi/youku（与 top-parsers.json platforms 一致）。"""
    if not flag:
        return ""
    f = flag.strip().lower().replace(" ", "").replace("_", "").replace("-", "")
    if "qq" in f or "腾讯" in f or "tencent" in f:
        return "qq"
    if "mgtv" in f or "芒果" in f or "imgo" in f:
        return "mgtv"
    if "qiyi" in f or "iqiyi" in f or "奇艺" in f or "爱奇艺" in f:
        return "qiyi"
    if "youku" in f or "优酷" in f:
        return "youku"
    return ""


def timeout_for(flag: str) -> float:
    """优酷出流较慢（实测 >12s），单独放宽超时；其余平台默认。"""
    if norm_flag(flag or "") == "youku":
        return 28.0
    return 16.0

# 缓存：vip_url -> (m3u8, ts)；失败 -> (None, ts)
_cache: dict[str, tuple[str | None, float]] = {}
CACHE_TTL_OK = 1800.0      # 成功 30min
CACHE_TTL_FAIL = 60.0      # 失败 60s
MAX_AGE = 3600.0

app = FastAPI(title="Ponyo JX Parse Server")

_browser = None
_browser_pw = None
_browser_lock = asyncio.Lock()
_GLOBAL_PAGE_SEM = asyncio.Semaphore(int(os.environ.get("JX_MAX_PAGES", "3")))
_INTERNAL_TOKEN = os.environ.get("JX_PARSE_TOKEN", "").strip()
_ALLOWED_VIP_SUFFIXES = (
    "v.qq.com", "iqiyi.com", "youku.com", "mgtv.com", "bilibili.com",
    "sohu.com", "le.com", "pptv.com", "1905.com", "ixigua.com",
    "douyin.com", "yangshipin.cn",
)


def _is_allowed_vip_url(url: str) -> bool:
    try:
        parts = urlsplit(url)
        if parts.scheme.lower() not in ("http", "https") or not parts.hostname:
            return False
        host = parts.hostname.lower()
        return any(host == s or host.endswith("." + s) for s in _ALLOWED_VIP_SUFFIXES)
    except Exception:
        return False


def _load_parsers() -> list[dict]:
    """从 top-parsers.json 读 type-0 解析器（含 name/platforms），失败回退硬编码。"""
    try:
        if TOP_PARSERS.is_file():
            d = json.loads(TOP_PARSERS.read_text(encoding="utf-8"))
            ps = [p for p in d.get("parsers", []) if p.get("type", 0) == 0]
            if ps:
                return ps
    except Exception:
        pass
    return [{"name": u, "url": u, "type": 0} for u in FALLBACK_PARSERS]


def _filter_parsers(parsers: list[dict], names: set[str] | None, flag: str | None) -> list[dict]:
    """按 name（指定时只用这些）和 flag（parser 声明了 platforms 且不含该平台则剔除）过滤。"""
    nf = norm_flag(flag or "")
    out = []
    for p in parsers:
        if names is not None and p.get("name") not in names:
            continue
        plats = p.get("platforms") or []
        if nf and plats and nf not in plats:
            continue
        out.append(p)
    return out


async def _get_browser():
    """懒加载共享 Chromium 浏览器实例。"""
    global _browser, _browser_pw
    async with _browser_lock:
        if _browser is None or not _browser.is_connected():
            from playwright.async_api import async_playwright
            if _browser_pw is None:
                _browser_pw = await async_playwright().start()
            _browser = await _browser_pw.chromium.launch(
                executable_path=str(CHROME_BIN),
                headless=True,
                args=["--no-sandbox", "--disable-gpu", "--disable-dev-shm-usage"],
            )
        return _browser


def _probe_direct_media(url: str, timeout: float = 5.0) -> bool:
    """用无自定义 Referer 的 Range GET 校验非 m3u8 直链，过滤 403/JSON/HTML/极小假视频。"""
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "Mozilla/5.0",
            "Range": "bytes=0-2047",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            status = getattr(resp, "status", None) or resp.getcode()
            if status not in (200, 206):
                print(f"[jx] skip direct status={status} {url[:160]}", flush=True)
                return False
            headers = resp.headers
            ctype = str(headers.get("Content-Type") or "").lower()
            if ctype.startswith(("text/", "application/json", "application/xml", "application/javascript")):
                print(f"[jx] skip direct ctype={ctype} {url[:160]}", flush=True)
                return False
            total_size: int | None = None
            crange = str(headers.get("Content-Range") or "")
            m = re.search(r"/(\d+)\s*$", crange)
            if m:
                total_size = int(m.group(1))
            else:
                clen = str(headers.get("Content-Length") or "").strip()
                if clen.isdigit():
                    total_size = int(clen)
            if total_size is not None and total_size < _MIN_DIRECT_MEDIA_BYTES:
                print(f"[jx] skip direct tiny={total_size} {url[:160]}", flush=True)
                return False
            head = resp.read(256) or b""
            stripped = head.lstrip().lower()
            if stripped.startswith((b"{", b"[", b"<!doctype", b"<html", b"<?xml", b"<xml")):
                print(f"[jx] skip direct non-media body {url[:160]}", flush=True)
                return False
            return True
    except urllib.error.HTTPError as e:
        print(f"[jx] skip direct http={e.code} {url[:160]}", flush=True)
        return False
    except Exception as e:
        print(f"[jx] skip direct err={type(e).__name__} {url[:160]}", flush=True)
        return False


def _media_usable(url: str) -> bool:
    """拦截到的媒体是否可返回给 App。

    - m3u8：明确过短的点播试看片返回 False，让其它解析器继续试。
    - 非 m3u8（mp4/mkv/ts 等）：发 Range GET 模拟电视播放器无 Referer 请求，
      拦截 403/文本/JSON/HTML/极小假视频（如 m1907.top 32B video.mp4）。
    """
    lowered = str(url or "").lower()
    if BAD_RE.search(lowered):
        return False
    path = lowered.split("?", 1)[0]
    if not (path.endswith((".m3u8", ".m3u")) or ".m3u8" in lowered):
        return _probe_direct_media(url)
    try:
        from ponyo_source_manager.probes.playback import inspect_hls_duration

        info = inspect_hls_duration(url)
    except Exception:
        return True
    if info.get("ok", True):
        return True
    print(f"[jx] skip {info.get('reason')} {url[:160]}", flush=True)
    return False


async def _first_usable(found: list[str], checked: set[str]) -> str | None:
    """对尚未检查过的拦截结果做时长过滤，返回第一条可用媒体。"""
    for u in list(found):
        if u in checked:
            continue
        checked.add(u)
        if await asyncio.to_thread(_media_usable, u):
            return u
    return None


async def _probe(parser_url: str, vip_url: str, timeout: float) -> str | None:
    """单个解析器：加载 parser+vip，拦截 m3u8 响应，返回首个可用命中。"""
    try:
        browser = await _get_browser()
    except Exception:
        return None
    page = None
    found: list[str] = []
    checked: set[str] = set()

    def on_resp(resp):
        try:
            u = resp.url
            if M3U8_RE.search(u) and not BAD_RE.search(u):
                found.append(u)
        except Exception:
            pass

    try:
        page = await browser.new_page()
        page.on("response", on_resp)
        try:
            await page.goto(
                parser_url + quote(vip_url, safe=""),
                timeout=int(timeout * 1000),
                wait_until="domcontentloaded",
            )
        except Exception:
            pass
        # 轮询等待可用 m3u8：试看片会被丢掉，继续等后续正片或超时
        deadline = time.time() + timeout
        while time.time() < deadline:
            usable = await _first_usable(found, checked)
            if usable:
                return usable
            await asyncio.sleep(0.5)
        return await _first_usable(found, checked)
    except Exception:
        return None
    finally:
        if page is not None:
            try:
                await page.close()
            except Exception:
                pass


async def _parse(vip_url: str, timeout: float = 12.0,
                 names: set[str] | None = None, flag: str | None = None) -> str | None:
    """并行尝试多个解析器，返回第一个出流的 m3u8。names 限定解析器，flag 限定平台。"""
    parsers = _filter_parsers(_load_parsers(), names, flag)
    if not parsers:
        return None
    # 使用全局信号量限制整个服务的 Chromium 并发页数，防止 tab 爆炸 OOM
    async def run(p: dict) -> str | None:
        async with _GLOBAL_PAGE_SEM:
            return await _probe(p["url"], vip_url, timeout)

    # FIRST_COMPLETED：第一个非空结果即返回
    tasks = [asyncio.create_task(run(p)) for p in parsers]
    try:
        pending = set(tasks)
        while pending:
            done, pending = await asyncio.wait(
                pending, timeout=timeout, return_when=asyncio.FIRST_COMPLETED
            )
            for t in done:
                try:
                    r = t.result()
                except Exception:
                    r = None
                if r:
                    return r
            if not done:
                break  # 全部超时
        return None
    finally:
        for t in tasks:
            if not t.done():
                t.cancel()


@app.get("/healthz")
async def healthz():
    return {"status": "ok", "chrome": CHROME_BIN.is_file()}


@app.get("/jx/parse")
async def jx_parse(
    url: str = Query(..., max_length=2000),
    name: str = Query("", max_length=200),
    parsers: str = Query("", max_length=2000),
    flag: str = Query("", max_length=32),
    x_ponyo_internal_token: str = Header("", alias="X-Ponyo-Internal-Token"),
):
    """解析 VIP url。

    - name:    指定只用某一个解析器（按 top-parsers.json 里的 name）
    - parsers: 逗号分隔的解析器 name 列表，限定可用范围（name 优先于 parsers）
    - flag:    平台 qq/mgtv/qiyi/youku，解析器声明了 platforms 且不含该平台时跳过
    """
    if _INTERNAL_TOKEN and x_ponyo_internal_token != _INTERNAL_TOKEN:
        return JSONResponse({"url": "", "error": "unauthorized"}, status_code=403, headers={"Cache-Control": "no-store"})
    if not _is_allowed_vip_url(url):
        return JSONResponse({"url": "", "error": "disallowed url"}, status_code=400, headers={"Cache-Control": "no-store"})

    names: set[str] | None = None
    if name.strip():
        names = {name.strip()}
    elif parsers.strip():
        names = {n.strip() for n in parsers.split(",") if n.strip()}
    flag = flag.strip() or None

    now = time.time()
    cache_key = f"{url}|{name}|{parsers}|{flag or ''}"
    # 缓存命中
    hit = _cache.get(cache_key)
    if hit and now - hit[1] < (CACHE_TTL_OK if hit[0] else CACHE_TTL_FAIL):
        m3u8, _ = hit
        if m3u8:
            return JSONResponse({"url": m3u8}, headers={"Cache-Control": "no-store"})
        return JSONResponse({"url": "", "error": "cached-fail"}, headers={"Cache-Control": "no-store"})

    m3u8 = await _parse(url, timeout=timeout_for(flag), names=names, flag=flag)
    # 缓存
    if len(_cache) > 500:
        _cache.clear()
    _cache[cache_key] = (m3u8, now)

    if m3u8:
        return JSONResponse({"url": m3u8}, headers={"Cache-Control": "no-store"})
    return JSONResponse({"url": "", "error": "parse-failed"}, headers={"Cache-Control": "no-store"})


if __name__ == "__main__":
    bind_host = os.environ.get("JX_BIND_HOST", "127.0.0.1")
    uvicorn.run(app, host=bind_host, port=8001, log_level="info")
