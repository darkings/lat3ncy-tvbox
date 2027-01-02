#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Sync verified PNG TV channel logos into subscription/assets/tv-logos/."""
from __future__ import annotations

import argparse
import json
import os
import re
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

ROOT = Path(os.environ.get("PONYO_ROOT", str(Path(__file__).resolve().parent.parent)))
ALIASES = {
    "凤凰中文": ["凤凰中文", "凤凰卫视中文台", "凤凰卫视"],
    "凤凰卫视": ["凤凰中文", "凤凰卫视中文台", "凤凰卫视"],
    "凤凰香港": ["凤凰香港", "凤凰卫视香港台", "凤凰香港台", "凤凰中文"],
    "北京纪实科教": ["北京纪实科教", "BRTV纪实科教", "北京纪实"],
    "北京纪实": ["北京纪实科教", "BRTV纪实科教", "北京纪实"],
    "上海纪实人文": ["上海纪实人文", "纪实人文", "上海纪实", "东方纪实"],
    "重庆纪实": ["重庆纪实", "重庆科教", "CQTV科教", "重庆卫视"],
}
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"


def _canonical_key(name: str) -> str:
    raw = str(name or "").strip()
    upper = raw.upper()
    if upper in ("CCTV5P", "CCTV5+", "CCTV-5+"):
        return "CCTV5+"
    if upper in ("CCTV4K", "CCTV-4K"):
        return "CCTV4K"
    if upper.startswith("CCTV-"):
        return "CCTV" + upper[5:]
    if upper.startswith("CCTV"):
        return upper
    if raw == "凤凰卫视":
        return "凤凰中文"
    if raw == "北京纪实":
        return "北京纪实科教"
    return raw


def _fetch_png(url: str, timeout: int = 10) -> bytes | None:
    req = urllib.request.Request(url, headers={"User-Agent": "PonyoTV-LogoSync/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            if int(getattr(r, "status", 200)) != 200:
                return None
            data = r.read(1_000_000)
            if data.startswith(PNG_MAGIC) and len(data) > 64:
                return data
    except Exception:
        return None
    return None


def _sync_one(channel: str, out_dir: Path, force: bool = False) -> tuple[str, str]:
    key = _canonical_key(channel)
    if not key:
        return channel, "skip"
    dest = out_dir / f"{key}.png"
    if not force and dest.is_file() and dest.stat().st_size > 64:
        return key, "cached"
    candidates = ALIASES.get(key) or ALIASES.get(channel) or [key]
    urls: list[str] = []
    for c in candidates:
        q = urllib.parse.quote(c, safe="")
        urls.append(f"https://gcore.jsdelivr.net/gh/fanmingming/live@main/tv/{q}.png")
        urls.append(f"https://cdn.jsdelivr.net/gh/fanmingming/live@main/tv/{q}.png")
        urls.append(f"https://epg.112114.xyz/logo/{q}.png")
        urls.append(f"https://gh-proxy.com/https://raw.githubusercontent.com/fanmingming/live/main/tv/{q}.png")
    for u in urls:
        data = _fetch_png(u)
        if data:
            tmp = dest.with_suffix(".png.tmp")
            tmp.write_bytes(data)
            os.replace(tmp, dest)
            return key, "downloaded"
    return key, "missing"


def _normalize_channel_name(name: str) -> str:
    """与 aggregate_live 保持一致的频道名归一化，避免台标 key 出现 CCTV-1/CCTV1 重复。"""
    raw = str(name or "").strip()
    if not raw:
        return ""
    try:
        import sys as _sys
        scripts_dir = str(Path(__file__).resolve().parent)
        if scripts_dir not in _sys.path:
            _sys.path.insert(0, scripts_dir)
        from aggregate_live import _normalize_channel_name as _agg_norm
        return _agg_norm(raw)
    except Exception:
        upper = raw.upper()
        if upper in ("CCTV5P", "CCTV5+", "CCTV-5+"):
            return "CCTV5+"
        if upper.startswith("CCTV-"):
            return "CCTV" + upper[5:]
        return raw


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--m3u", default=str(ROOT / "subscription" / "aggregated-live.m3u"))
    p.add_argument("--plan", default=str(ROOT / "config" / "live_channel_plan.json"))
    p.add_argument("--out-dir", default=str(ROOT / "subscription" / "assets" / "tv-logos"))
    p.add_argument("--workers", type=int, default=8)
    p.add_argument("--force", action="store_true")
    args = p.parse_args()

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    raw_names: set[str] = set()
    m3u_path = Path(args.m3u)
    if m3u_path.is_file():
        text = m3u_path.read_text(encoding="utf-8", errors="replace")
        raw_names.update(re.findall(r'tvg-name="([^"]+)"', text))
    plan_path = Path(args.plan)
    if plan_path.is_file():
        plan = json.loads(plan_path.read_text(encoding="utf-8"))
        for grp in (plan.get("channels") or []):
            if isinstance(grp, str):
                raw_names.add(grp)
            elif isinstance(grp, dict) and grp.get("name"):
                raw_names.add(str(grp["name"]))
        tiers = plan.get("tiers") or {}
        if isinstance(tiers, dict):
            for tier_val in tiers.values():
                if isinstance(tier_val, dict):
                    for ch in (tier_val.get("channels") or []):
                        if isinstance(ch, str) and ch.strip():
                            raw_names.add(ch.strip())
    names = {n for raw in raw_names if (n := _normalize_channel_name(raw))}

    stats = {"cached": 0, "downloaded": 0, "missing": 0, "skip": 0}
    missing: list[str] = []
    with ThreadPoolExecutor(max_workers=args.workers) as ex:
        futs = [ex.submit(_sync_one, n, out_dir, args.force) for n in sorted(names)]
        for f in as_completed(futs):
            k, st = f.result()
            stats[st] = stats.get(st, 0) + 1
            if st == "missing":
                missing.append(k)
    print(f"[tv-logos] total={len(names)} stats={stats} missing={sorted(missing)}")


if __name__ == "__main__":
    main()
