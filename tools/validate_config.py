#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
validate_config.py —— TVBox 配置文件发布前校验
用法: python validate_config.py <config.json> [--check-assets <assets/ponyo.json>]
返回: 0=通过, 1=存在错误（阻断发布）
"""
import argparse
import hashlib
import io
import json
import sys
from pathlib import Path

# Windows 控制台默认 GBK，强制 UTF-8 输出避免中文乱码
if hasattr(sys.stdout, "buffer"):
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
if hasattr(sys.stderr, "buffer"):
    sys.stderr = io.TextIOWrapper(sys.stderr.buffer, encoding="utf-8", errors="replace")

REQUIRED_SITE_FIELDS = ["key", "name", "type", "api"]
# type 合法取值：0=XML采集 1=JSON采集 2=混合/特殊兼容 3=爬虫(csp_*) 4=T4/JSONP
VALID_TYPES = {0, 1, 2, 3, 4}


def _check_rel_path(base_dir: Path, value: object, ctx: str) -> int:
    if not isinstance(value, str) or not value.startswith("./"):
        return 0
    rel = value.split(";md5;", 1)[0].split("?", 1)[0]
    target = base_dir / rel
    if not target.exists():
        print(f"[ERROR] {ctx} 相对路径文件不存在: {rel}")
        return 1
    return 0


def validate(path: str, *, check_assets: str | None = None) -> int:
    """校验配置文件，返回错误数量。"""
    cfg_path = Path(path)
    base_dir = cfg_path.parent
    try:
        raw_bytes = cfg_path.read_bytes()
        cfg = json.loads(raw_bytes.decode("utf-8"))
    except json.JSONDecodeError as e:
        print(f"[FATAL] JSON 语法错误: {e}")
        return 1
    except FileNotFoundError:
        print(f"[FATAL] 文件不存在: {path}")
        return 1

    errors = 0
    sites = cfg.get("sites", [])
    print(f"共 {len(sites)} 个源，开始校验...")

    seen_keys = set()
    for idx, site in enumerate(sites):
        if not isinstance(site, dict):
            print(f"[ERROR] sites[{idx}] 不是对象")
            errors += 1
            continue
        site_id = f"sites[{idx}] (key={site.get('key', '?')})"

        for field in REQUIRED_SITE_FIELDS:
            if field not in site:
                print(f"[ERROR] {site_id} 缺少必填字段: {field}")
                errors += 1

        key = site.get("key")
        if key:
            if key in seen_keys:
                print(f"[ERROR] {site_id} key 重复: {key}")
                errors += 1
            seen_keys.add(key)

        stype = site.get("type")
        if not isinstance(stype, int) or isinstance(stype, bool):
            print(f"[ERROR] {site_id} type 必须为整数，实际={stype!r}")
            errors += 1
        elif stype not in VALID_TYPES:
            print(f"[WARN] {site_id} type={stype} 非常见取值，请确认")

        api = site.get("api")
        if not isinstance(api, str) or not api.strip():
            print(f"[ERROR] {site_id} api 必须为非空字符串")
            errors += 1
        else:
            if api.startswith("csp_") and stype != 3:
                print(f"[ERROR] {site_id} api 为 {api}（csp_*）但 type={stype}，应为 3")
                errors += 1
            errors += _check_rel_path(base_dir, api, f"{site_id}.api")
        errors += _check_rel_path(base_dir, site.get("ext"), f"{site_id}.ext")
        errors += _check_rel_path(base_dir, site.get("jar"), f"{site_id}.jar")

    # 校验 parses
    parses = cfg.get("parses", [])
    seen_parse_urls = set()
    for idx, p in enumerate(parses):
        if not isinstance(p, dict):
            print(f"[ERROR] parses[{idx}] 不是对象")
            errors += 1
            continue
        ptype = p.get("type")
        if not isinstance(ptype, int) or isinstance(ptype, bool):
            print(f"[ERROR] parses[{idx}] ({p.get('name', '?')}) type 必须为整数，实际={ptype!r}")
            errors += 1
        purl = str(p.get("url") or "").strip()
        if purl and purl in seen_parse_urls:
            print(f"[WARN] parses[{idx}] ({p.get('name', '?')}) 存在重复 url: {purl}")
        seen_parse_urls.add(purl)

    # 校验 ads 去重
    ads = cfg.get("ads", [])
    if len(ads) != len(set(ads)):
        print(f"[WARN] ads 存在重复项: 总计 {len(ads)}，去重后 {len(set(ads))}")

    # 校验 lives 无双重代理
    for idx, live in enumerate(cfg.get("lives", [])):
        if isinstance(live, dict):
            lurl = str(live.get("url") or "")
            if "cdn.jsdelivr.net" in lurl and lurl.count("https://") > 1:
                print(f"[ERROR] lives[{idx}] ({live.get('name', '?')}) 含双重代理 URL: {lurl}")
                errors += 1

    # 可选：校验与内置 assets/ponyo.json 一致性
    if check_assets:
        assets_path = Path(check_assets)
        if not assets_path.is_file():
            print(f"[ERROR] 内置兜底文件不存在: {assets_path}")
            errors += 1
        else:
            h1 = hashlib.sha256(raw_bytes).hexdigest()
            h2 = hashlib.sha256(assets_path.read_bytes()).hexdigest()
            if h1 != h2:
                print(f"[ERROR] 与 {assets_path} 内容不一致: {h1[:12]} != {h2[:12]}")
                errors += 1

    print(f"校验完成，共 {errors} 个错误")
    return errors


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("config")
    parser.add_argument("--check-assets", default=None)
    args = parser.parse_args()
    sys.exit(1 if validate(args.config, check_assets=args.check_assets) > 0 else 0)
