#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""服务器每日订阅发布（云服务器 cron 运行，替代 Windows 定时任务）。

流程（全部在服务器完成）：
1. 查询生产库 allow+hard_pass 点播源数量
2. 数量 < 29：临时版（limit=95）；>= 29：正式版（limit=29）
3. 用生产环境生成订阅 -> 写入发布仓库 subscription/ponyo.json
4. git 提交并推送 GitHub（jsDelivr CDN 生效）
5. purge jsDelivr（避免 12h 缓存等待）
6. 追加日志

用法：
    python daily_publish.py [--push]
"""

import json
import os
import shutil
import sqlite3
import subprocess
import sys
import time
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

from ponyo_source_manager.core.alerts import send_webhook_alert

SM_DIR = Path("/opt/ponyo-source-manager")
PUBLISH_REPO = Path("/opt/ponyo-publish")
TEMPLATE = SM_DIR / "ponyo-template.json"
GEN_SCRIPT = SM_DIR / "scripts" / "generate_temp_subscription.py"
DB = SM_DIR / "data" / "sources.db"
REMOTE_OUT = SM_DIR / "subscription" / "ponyo-temp.json"
# 对外服务文件（api.ponyo.fun/ponyo.json，children-api 挂载目录，发布即时生效）
SERVE_TARGET = SM_DIR / "subscription" / "ponyo.json"
# 聚合直播 M3U（aggregate_live.py 已直接输出到对外目录；若旧位置存在则兼容拷贝）
AGG_M3U_LEGACY_SRC = SM_DIR / "src" / "subscription" / "aggregated-live.m3u"
AGG_M3U_SERVE = SM_DIR / "subscription" / "aggregated-live.m3u"
# git 发布仓库文件（jsDelivr 备份地址）
GIT_TARGET = PUBLISH_REPO / "subscription" / "ponyo.json"
LOG = PUBLISH_REPO / "subscription" / "update-log.txt"

CDN_PURGE_URLS = [
    "https://purge.jsdelivr.net/gh/4x1ons/ponyo-tv@main/subscription/ponyo.json",
    "https://purge.jsdelivr.net/gh/4x1ons/ponyo-tv@main/subscription/aggregated-live.m3u",
]

# 点播源数量达到该值即切换正式版（工具源不计入；正式配额 29 点播）
TARGET_VOD = 29
# 临时版点播源上限（用户放宽到 95）
TEMP_LIMIT = 95


def sh(argv: list, timeout: int = 300, env: dict | None = None) -> str:
    r = subprocess.run(
        argv,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        env=env,
    )
    if r.returncode != 0:
        raise RuntimeError(f"命令失败: {argv}\n{r.stderr[-2000:]}")
    return r.stdout


def ensure_repo() -> None:
    """发布仓库不存在时自动重建（sparse + blob:none，避免 139MB 全量）。"""
    if (PUBLISH_REPO / ".git").exists():
        return
    sh(["rm", "-rf", str(PUBLISH_REPO)])
    sh(
        [
            "git",
            "clone",
            "--depth",
            "1",
            "--filter=blob:none",
            "--sparse",
            "git@github.com:4x1ons/ponyo-tv.git",
            str(PUBLISH_REPO),
        ]
    )
    sh(["git", "-C", str(PUBLISH_REPO), "sparse-checkout", "set", "subscription"])


def count_approved_vod() -> int:
    con = sqlite3.connect(DB)
    try:
        rows = con.execute(
            """
            SELECT r.raw_json
            FROM list_state ls
            JOIN dedup_group dg ON ls.fingerprint = dg.fingerprint
            JOIN raw_source r ON dg.primary_raw_id = r.id
            WHERE ls.state IN ('allow', 'hard_pass')
            """
        ).fetchall()
    except Exception:
        try:
            n = con.execute(
                "SELECT COUNT(*) FROM list_state WHERE state IN ('allow','hard_pass')"
            ).fetchone()[0]
            return n
        finally:
            con.close()
    else:
        con.close()
    count = 0
    for (raw_json,) in rows:
        try:
            obj = json.loads(raw_json)
        except Exception:
            continue
        key = str(obj.get("key") or "")
        if key in ("drpy_js_豆瓣", "Ponyo_Children", "配置中心", "本地", "LiveAiDouYu"):
            continue
        count += 1
    return count


def validate_adult_compliance(data: dict) -> None:
    """Layer 5 publish compliance hard gate: block any adult source or wild category."""
    from ponyo_source_manager.core.source_filters import (
        ALLOWED_OUTPUT_CATEGORIES,
        MUSIC_ALLOWED_CATEGORIES,
        is_adult_category_list,
        is_adult_source,
        is_music_exempt_site,
    )

    for s in data.get("sites", []):
        name = str(s.get("name") or s.get("key") or "")
        key = str(s.get("key") or "")
        api = str(s.get("api") or "")
        site_type = s.get("type")
        if is_adult_source(name, api, key=key):
            raise RuntimeError(f"发布合规门禁拦截成人源: {name} ({api})")
        cats = s.get("categories")
        if isinstance(cats, list) and cats:
            is_music = is_music_exempt_site(name=name, key=key, api=api, categories=cats)
            bad, reason = is_adult_category_list(cats, is_music_exempt=is_music)
            if bad:
                raise RuntimeError(f"发布合规门禁拦截异常/成人分类源: {name} ({reason}) cats={cats[:6]}")
            if site_type in (0, 1) and not is_music and key not in ("drpy_js_豆瓣", "Ponyo_Children"):
                for c in cats:
                    cs = str(c).strip()
                    if cs and cs not in ALLOWED_OUTPUT_CATEGORIES:
                        raise RuntimeError(f"发布合规门禁拦截非白名单分类: {name} -> {cs}")


def validate(data: dict) -> str:
    sites = data.get("sites", [])
    if not sites:
        raise RuntimeError("订阅为空")
    for s in sites:
        name = s.get("name") or s.get("key")
        jar = str(s.get("jar", "") or "").lower()
        if "127.0.0.1" in jar or "localhost" in jar:
            raise RuntimeError(f"订阅含本机 jar: {name}")
        api = str(s.get("api", "") or "").lower()
        is_local_drpys = s.get("type") == 4 and "127.0.0.1:5757/api/" in api
        if not is_local_drpys and ("127.0.0.1" in api or "localhost" in api or "[::1]" in api):
            raise RuntimeError(f"订阅含本机不可达 api: {name} ({api})")
        if not isinstance(s.get("type"), int) or isinstance(s.get("type"), bool):
            raise RuntimeError(f"订阅含非法 type 字段: {name} ({s.get('type')!r})")
    validate_adult_compliance(data)
    tool = sum(1 for s in sites if s.get("key") in ("drpy_js_豆瓣", "配置中心", "本地"))
    vod = len(sites) - tool
    return f"总源 {len(sites)}（工具 {tool} + 点播 {vod}）"


def purge_cdn() -> list[tuple[str, int]]:
    """jsDelivr purge（GET 方式，CF+FY 双提供商刷新 ponyo.json 与 aggregated-live.m3u）。"""
    statuses: list[tuple[str, int]] = []
    for url in CDN_PURGE_URLS:
        with urllib.request.urlopen(url, timeout=60) as r:
            statuses.append((url, r.status))
    return statuses


def log(limit: int, desc: str, pushed: bool, changed: bool) -> None:
    ts = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    line = f"{ts} limit={limit} {desc} pushed={pushed} changed={changed}\n"
    LOG.parent.mkdir(parents=True, exist_ok=True)
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(line)


def refresh_children_cache() -> None:
    """日更前刷新儿童缓存库（非致命，失败仅告警不阻塞订阅发布）。"""
    try:
        child_env = os.environ.copy()
        child_env.setdefault("PYTHONPATH", str(SM_DIR / "src"))
        child_env.setdefault("PONYO_ROOT", str(SM_DIR))
        child_env.setdefault("CHILDREN_API_URL", "https://api.ponyo.fun")
        child_env.setdefault("DRPY2_BASE_URL", "http://127.0.0.1:5757")
        child_env.setdefault("DRPY2_CONFIG_URL", "http://127.0.0.1:5757/config/1?pwd=ponyo-local-drpy")
        adapter_path = SM_DIR / "drpy2" / "drpys-http-adapter.js"
        if "DRPY2_ADAPTER" not in child_env and adapter_path.is_file():
            child_env["DRPY2_ADAPTER"] = str(adapter_path)
        sh(
            [
                str(SM_DIR / ".venv/bin/python"),
                "-m",
                "ponyo_source_manager.publishing.children_aggregate",
                "--db",
                str(DB),
            ],
            timeout=240,
            env=child_env,
        )
        print("[children] children_cache.db refreshed")
    except Exception as exc:
        print(f"WARN: children_aggregate skipped: {exc}", file=sys.stderr)
        try:
            send_webhook_alert("儿童缓存刷新失败", str(exc)[:300], level="warn")
        except Exception:
            pass


def check_scoring_marker_freshness(max_age_hours: float = 36.0) -> bool:
    """检查 scoring_success.marker 新鲜度，过期或缺失时发出告警。"""
    marker = SM_DIR / "data" / "scoring_success.marker"
    if not marker.is_file():
        msg = f"scoring_success.marker 缺失: {marker}"
        print(f"WARN: {msg}", file=sys.stderr)
        try:
            send_webhook_alert("评分完成标记缺失", msg, level="warn")
        except Exception:
            pass
        return False
    age_h = (time.time() - marker.stat().st_mtime) / 3600.0
    if age_h > max_age_hours:
        msg = f"scoring_success.marker 已过期 ({age_h:.1f}h > {max_age_hours:.0f}h)"
        print(f"WARN: {msg}", file=sys.stderr)
        try:
            send_webhook_alert("评分完成标记过期", msg, level="warn")
        except Exception:
            pass
        return False
    return True


def _acquire_publish_lock():
    """与 aggregate_live 共享发布仓库排他锁，防止并发 git reset/commit 冲突。"""
    lock_path = SM_DIR / "data" / "publish_repo.lock"
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    fh = open(lock_path, "a+", encoding="utf-8")
    try:
        import fcntl
        fcntl.flock(fh.fileno(), fcntl.LOCK_EX)
    except ImportError:
        pass
    return fh


def _release_publish_lock(fh) -> None:
    if fh is None:
        return
    try:
        import fcntl
        fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
    except Exception:
        pass
    try:
        fh.close()
    except Exception:
        pass


def run_daily_health_summary() -> None:
    """生成每日健康摘要并触发阈值告警（无论订阅是否有变更均执行）。"""
    try:
        import sys as _sys
        if str(SM_DIR / "scripts") not in _sys.path:
            _sys.path.insert(0, str(SM_DIR / "scripts"))
        import daily_health_summary
        summary = daily_health_summary.build_health_summary(DB)
        summary_path = SM_DIR / "reports" / "daily-health-summary.json"
        summary_path.parent.mkdir(parents=True, exist_ok=True)
        summary_path.write_text(
            json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        daily_health_summary.check_health_alerts(summary, min_allow=15, min_hard_pass=15)
    except Exception as summary_exc:
        print(f"WARN: health summary skipped: {summary_exc}", file=sys.stderr)


def _atomic_write_text(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    os.replace(tmp, path)


def _count_vod_sites(data: dict) -> int:
    sites = data.get("sites", [])
    return sum(
        1 for s in sites
        if s.get("key") not in ("drpy_js_豆瓣", "Ponyo_Children", "配置中心", "本地")
    )


def validate_publish_safety(
    data: dict,
    prev_path: Path | None,
    *,
    min_vod: int = 40,
    max_drop_ratio: float = 0.45,
    expected_limit: int | None = None,
    force: bool = False,
) -> None:
    """发布熔断校验：防止异常运行把健康订阅骤降覆盖上线；允许正式配额切换。"""
    if force:
        return
    effective_min = min(min_vod, max(10, int(expected_limit * 0.8))) if expected_limit else min_vod
    vod_count = _count_vod_sites(data)
    if vod_count < effective_min:
        raise RuntimeError(f"发布熔断: 点播源数量过少 ({vod_count} < {effective_min})，拒绝覆盖线上订阅")
    if prev_path is not None and prev_path.is_file():
        try:
            prev_data = json.loads(prev_path.read_text(encoding="utf-8"))
            prev_vod = _count_vod_sites(prev_data)
        except Exception:
            prev_vod = 0
        # 正式模式切换（如 TEMP_LIMIT=95 -> TARGET_VOD=29）且已达到目标配额 80% 以上时放行
        is_formal_switch = (
            expected_limit is not None
            and expected_limit < prev_vod
            and vod_count >= int(expected_limit * 0.8)
        )
        if not is_formal_switch and prev_vod >= effective_min:
            drop_ratio = (prev_vod - vod_count) / float(prev_vod)
            if drop_ratio > max_drop_ratio:
                raise RuntimeError(
                    f"发布熔断: 点播源跌幅过大 ({prev_vod} -> {vod_count}, -{drop_ratio * 100:.1f}% > {max_drop_ratio * 100:.0f}%)，拒绝覆盖线上订阅"
                )


def main() -> None:
    do_push = "--push" in sys.argv
    force_publish = "--force" in sys.argv
    t0 = time.time()
    refresh_children_cache()
    check_scoring_marker_freshness()
    ensure_repo()
    n = count_approved_vod()
    limit = TARGET_VOD if n >= TARGET_VOD else TEMP_LIMIT
    mode = "正式版" if limit == TARGET_VOD else "临时版"
    print(
        f"[{datetime.now().isoformat()}] 已通过验证点播源: {n} -> {mode} (limit={limit})"
    )

    sh(
        [
            str(SM_DIR / ".venv/bin/python"),
            str(GEN_SCRIPT),
            "--db",
            str(DB),
            "--template",
            str(TEMPLATE),
            "--output",
            str(REMOTE_OUT),
            "--limit",
            str(limit),
        ]
    )
    data = json.loads(REMOTE_OUT.read_text(encoding="utf-8"))
    desc = validate(data)
    validate_publish_safety(
        data,
        SERVE_TARGET,
        expected_limit=limit,
        force=force_publish,
    )

    # 先在 staging 文件上执行相对路径资产固化与失效站点剔除，通过二次熔断校验后再原子替换线上文件
    staged_sub = REMOTE_OUT.with_suffix(".staged.json")
    _atomic_write_text(staged_sub, json.dumps(data, ensure_ascii=False, indent=2))
    materialize_script = SM_DIR / "scripts" / "materialize_relative_assets.py"
    sh([
        str(SM_DIR / ".venv/bin/python"),
        str(materialize_script),
        "--subscription", str(staged_sub),
        "--db", str(DB),
        "--output", str(PUBLISH_REPO / "subscription"),
        "--prune-failed",
    ], timeout=600)

    final_data = json.loads(staged_sub.read_text(encoding="utf-8"))
    desc = validate(final_data)
    validate_publish_safety(
        final_data,
        SERVE_TARGET,
        expected_limit=limit,
        force=force_publish,
    )
    final_json = json.dumps(final_data, ensure_ascii=False, indent=2)

    # 原子写入对外服务文件（api.ponyo.fun 即时生效）
    _atomic_write_text(SERVE_TARGET, final_json)
    # 仅在对外目录缺失时从旧路径兜底同步聚合直播 M3U
    if not AGG_M3U_SERVE.is_file() and AGG_M3U_LEGACY_SRC.is_file() and AGG_M3U_LEGACY_SRC.stat().st_size > 100:
        shutil.copyfile(AGG_M3U_LEGACY_SRC, AGG_M3U_SERVE)

    # 使用与 aggregate_live 共享的排他锁保护 /opt/ponyo-publish git 操作
    lock_fh = _acquire_publish_lock()
    pushed = False
    changed = ""
    try:
        # 先硬对齐远端（PUBLISH_REPO 为只写发布镜像，避免历史分叉导致 fast-forward 失败）
        sh(["git", "-C", str(PUBLISH_REPO), "fetch", "--depth", "1", "origin", "main"])
        sh(["git", "-C", str(PUBLISH_REPO), "reset", "--hard", "origin/main"])
        # 同步聚合直播 M3U 到发布仓库（GitHub + jsDelivr 备份同步刷新）
        git_agg_target = PUBLISH_REPO / "subscription" / "aggregated-live.m3u"
        if AGG_M3U_SERVE.is_file() and AGG_M3U_SERVE.stat().st_size > 100:
            git_agg_target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(AGG_M3U_SERVE, git_agg_target)
        _atomic_write_text(GIT_TARGET, final_json)

        # 把依赖文件一并加入 git（subscription 目录下所有变化）
        sh(["git", "-C", str(PUBLISH_REPO), "add", "subscription/"])
        changed = sh(
            ["git", "-C", str(PUBLISH_REPO), "diff", "--cached", "--name-only"]
        ).strip()
        if not changed:
            print("订阅内容无变化，跳过提交/推送")
            run_daily_health_summary()
            log(limit, desc, False, False)
            print(f"完成，耗时 {time.time() - t0:.1f}s")
            return
        msg = f"订阅日更：{desc}（limit={limit}）\n\n已通过源 {n}，采用{mode}（limit={limit}）"
        sh(["git", "-C", str(PUBLISH_REPO), "commit", "-m", msg])
        if do_push:
            sh(["git", "-C", str(PUBLISH_REPO), "push", "origin", "main"])
            pushed = True
            try:
                status = purge_cdn()
                print(f"CDN purge: {status}")
            except Exception as purge_exc:
                print(f"WARN: CDN purge failed (non-fatal): {purge_exc}", file=sys.stderr)
    finally:
        _release_publish_lock(lock_fh)

    run_daily_health_summary()
    log(limit, desc, pushed, True)
    print(
        f"完成，耗时 {time.time() - t0:.1f}s；{'已推送+已刷新CDN' if pushed else '未推送'}"
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        send_webhook_alert("订阅日更失败", str(e), level="error")
        print(f"ERROR: {e}", file=sys.stderr)
        sys.exit(1)
