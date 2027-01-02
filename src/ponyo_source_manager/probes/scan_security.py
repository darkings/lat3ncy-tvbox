#!/usr/bin/env python3
"""静态安全扫描：文本危险规则匹配 + jar md5 完整性校验（纯函数段）。"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import sqlite3
from concurrent.futures import ThreadPoolExecutor, as_completed
import time
import urllib.error
import zipfile
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit

from ponyo_source_manager.core import net
from ponyo_source_manager.core.common import DATA_DIR, assert_no_proxy, strip_md5
from ponyo_source_manager.core.db import connect as db_connect, utc_cutoff_iso

MAX_JAR_BYTES = 32 * 1024 * 1024
MAX_JAR_ENTRIES = 20_000
MAX_JAR_UNCOMPRESSED_BYTES = 256 * 1024 * 1024
# 预留写库/出报告时间，避免跑到 2700s 被 SIGKILL 导致本轮证据全部丢失。
SCAN_FETCH_DEADLINE_SECONDS = 2400.0
# 冷却窗口：同一 URL 任意指纹成功/失败后，其它指纹 24h 内不再打网络。
FETCH_COOLDOWN_HOURS = 24.0

# 方案E：失败 URL 指数退避。
# 原逻辑失败后仅冷却 24h，之后无条件重试。实测失败 URL 理论耗时 11.2h
# （JAR 3 候选 × 8s = 24s/URL），远超 40min 预算，导致 4322 个 URL 被
# skipped_fetch_deadline 跳过。改为按连续失败次数指数退避：
#   第1次 24h / 第2次 48h / 第3次 96h / 第4次 168h(7天) / 第5次+ 336h(14天)
# 死链不再每天消耗预算，预算可分配给真正需要扫描的 URL。
FAIL_BACKOFF_HOURS = (24.0, 48.0, 96.0, 168.0, 336.0)

# 方案E：JAR 抓取超时从 8s 缩短到 5s。
# 实测 gh-proxy.com 正常响应 <2s，8s 对死链是纯浪费。
JAR_FETCH_TIMEOUT_SECONDS = 5.0

# 方案E：连续失败 >= 该次数后，JAR 只试首个候选（gh-proxy），
# 不再回退 raw.githubusercontent.com / 原始 URL，避免 3× 超时。
JAR_SINGLE_CANDIDATE_AFTER_FAILURES = 2

# 方案A：并发预抓取。
# 原实现完全串行抓取，3891 个 URL 在 40min 预算内扫不完
# （skipped_fetch_deadline=1387）。改为按 host 分组并发：
#   - 同 host 串行（防目标限流，RateLimiter 已线程安全）
#   - 跨 host 并发（ThreadPoolExecutor）
# 与 probe_conn 的 16 workers 保持一致。
SCAN_FETCH_WORKERS = 16
# 单批预抓取的 URL 上限，控制内存（并发持有多个 JAR 字节，单个最大 32MB）。
SCAN_PREFETCH_BATCH = 100
# 单轮扫描内同域名连续失败达到阈值后触发熔断，避免死域名占满 25 分钟预算。
HOST_FAIL_CIRCUIT_THRESHOLD = 5
TEXT_FETCH_TIMEOUT_SECONDS = 8.0

# 已批准并物化的 jar 本地缓存（materialize_approved_assets 输出）,
# 按 content_sha256 命名。命中缓存的 jar 无需重复下载（无代理环境下
# 大量无效 jar 引用的网络超时是 scan_security 每轮 4 小时+ 的根源）。
APPROVED_JAR_DIR = DATA_DIR / "approved-assets" / "jar"

_SECRET_RE = re.compile(
    r"(?i)(token|password|authorization)\s*[=:]\s*(?:basic\s+)?[\"']?([^\s\"'<>]{6,})"
)

_FALLBACK_RULES = [
    {
        "rule_id": "suspect-killProcess",
        "pattern": r"android\.os\.Process\.killProcess",
        "severity": "high",
    },
    {
        "rule_id": "suspect-SystemExit",
        "pattern": r"System\.exit\s*\(",
        "severity": "high",
    },
    {
        "rule_id": "suspect-RuntimeExec",
        "pattern": r"Runtime\.getRuntime\(\)\.exec",
        "severity": "high",
    },
    {
        "rule_id": "suspect-Base64APK",
        "pattern": r"base64.*(?:UEsDBBQ|PK\x03\x04)",
        "severity": "high",
    },
]


def load_rules(path: str) -> list[dict]:
    try:
        rules = json.loads(Path(path).read_text(encoding="utf-8"))
    except Exception:
        rules = []
    # Merge fallbacks
    existing_ids = {r["rule_id"] for r in rules}
    for fr in _FALLBACK_RULES:
        if fr["rule_id"] not in existing_ids:
            rules.append(fr)
    return rules


def sanitize_evidence(text: str, start: int, end: int, width: int = 160) -> str:
    lo = max(0, start - width // 4)
    hi = min(len(text), end + width // 2)
    snippet = text[lo:hi].replace("\n", " ").replace("\r", " ")
    snippet = _SECRET_RE.sub(lambda m: f"{m.group(1)}={'*' * 4}", snippet)
    return snippet[:width]


def match_text_rules(text: str, rules: list[dict]) -> list[dict]:
    out = []
    for rule in rules:
        m = re.search(rule["pattern"], text)
        if m:
            out.append(
                {
                    "rule_id": rule["rule_id"],
                    "severity": rule["severity"],
                    "evidence": sanitize_evidence(text, m.start(), m.end()),
                }
            )
    return out


def check_jar_md5(declared_md5, jar_bytes, host, allow_hosts) -> dict | None:
    declared = (declared_md5 or "").strip().lower()
    if declared:
        actual = hashlib.md5(jar_bytes).hexdigest()
        if actual != declared:
            return {
                "rule_id": "jar-md5-mismatch",
                "severity": "high",
                "evidence": f"declared={declared[:12]}.. actual={actual[:12]}..",
            }
        return None
    if host in allow_hosts:
        return {
            "rule_id": "jar-unpinned",
            "severity": "low",
            "evidence": f"no md5 declared, host allowlisted: {host}",
        }
    return {
        "rule_id": "jar-unverified",
        "severity": "medium",
        "evidence": f"no md5 declared, host not allowlisted: {host}",
    }


def inspect_jar_bytes(
    declared_md5: str,
    jar_bytes: bytes,
    host: str,
    allow_hosts: set[str],
) -> dict:
    """Validate JAR structure and hashes without loading or decompiling code."""
    actual_md5 = hashlib.md5(jar_bytes).hexdigest()
    sha256 = hashlib.sha256(jar_bytes).hexdigest()
    findings: list[dict] = []
    md5_finding = check_jar_md5(declared_md5, jar_bytes, host, allow_hosts)
    if md5_finding:
        findings.append(md5_finding)
    metadata = {
        "actual_md5": actual_md5,
        "content_sha256": sha256,
        "size_bytes": len(jar_bytes),
        "archive_entry_count": 0,
    }
    if not jar_bytes.startswith((b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08")):
        findings.append(
            {
                "rule_id": "jar-invalid-format",
                "severity": "high",
                "evidence": "downloaded file is not a ZIP/JAR archive",
            }
        )
        return {"validation_status": "invalid", "findings": findings, **metadata}
    try:
        with zipfile.ZipFile(io.BytesIO(jar_bytes)) as archive:
            entries = archive.infolist()
    except (zipfile.BadZipFile, OSError) as exc:
        findings.append(
            {
                "rule_id": "jar-invalid-archive",
                "severity": "high",
                "evidence": f"ZIP directory cannot be parsed: {type(exc).__name__}",
            }
        )
        return {"validation_status": "invalid", "findings": findings, **metadata}

    metadata["archive_entry_count"] = len(entries)
    uncompressed = sum(max(0, int(item.file_size)) for item in entries)
    compressed = sum(max(0, int(item.compress_size)) for item in entries)
    if len(entries) > MAX_JAR_ENTRIES or uncompressed > MAX_JAR_UNCOMPRESSED_BYTES:
        findings.append(
            {
                "rule_id": "jar-archive-bomb",
                "severity": "high",
                "evidence": f"entries={len(entries)} uncompressed={uncompressed}",
            }
        )
    elif compressed and uncompressed / compressed > 1_000:
        findings.append(
            {
                "rule_id": "jar-suspicious-compression",
                "severity": "high",
                "evidence": f"compression_ratio={uncompressed / compressed:.1f}",
            }
        )
    if any(item.flag_bits & 0x1 for item in entries):
        findings.append(
            {
                "rule_id": "jar-encrypted-entry",
                "severity": "high",
                "evidence": "archive contains encrypted entries",
            }
        )
    suspicious = sorted(
        {
            item.filename
            for item in entries
            if item.filename.lower().endswith((".apk", ".dex", ".so", ".exe", ".dll"))
        }
    )
    if suspicious:
        findings.append(
            {
                "rule_id": "jar-embedded-binary",
                "severity": "medium",
                "evidence": "embedded binary entries: " + ", ".join(suspicious[:5]),
            }
        )
    has_java_content = any(
        item.filename.upper() == "META-INF/MANIFEST.MF"
        or item.filename.lower().endswith(".class")
        for item in entries
    )
    if not has_java_content:
        findings.append(
            {
                "rule_id": "jar-missing-java-content",
                "severity": "high",
                "evidence": "archive has neither Java classes nor a JAR manifest",
            }
        )

    severities = {finding["severity"] for finding in findings}
    non_pin_severities = {
        finding["severity"]
        for finding in findings
        if finding["rule_id"] not in {"jar-unpinned", "jar-unverified"}
    }
    if "high" in severities:
        status = "invalid"
    elif "medium" in non_pin_severities:
        status = "review_required"
    elif not declared_md5:
        status = "unpinned"
    elif "medium" in severities:
        status = "review_required"
    else:
        status = "verified"
    return {"validation_status": status, "findings": findings, **metadata}


_GH_PROXY_PREFIX = "https://gh-proxy.com/"
# raw.liucn.cc/box/* is occasionally slow to serve jars; the same bytes are
# published to liu673cn/box@main (blob sha256 verified at approval time).
_LIUCN_GH_MIRROR = ("https://raw.liucn.cc/box/(.+)", "liu673cn/box", "main")


def _jar_fetch_candidates(url: str) -> list[str]:
    """Return equivalent GitHub CDN/raw URLs, verified accelerator first.

    jsDelivr returns HTTP 403 for every .jar under gaotianliuyun/gao, and
    direct raw.githubusercontent.com reads are too slow for the 60s fetch
    window from the no-proxy host. gh-proxy.com is the only CDN verified to
    serve the full jar within seconds on jie; it stays first, the raw URL
    preserves provenance, and the original URL remains as a last fallback.
    """
    liucn = re.match(_LIUCN_GH_MIRROR[0], url)
    if liucn:
        gh_raw = (
            f"https://raw.githubusercontent.com/{_LIUCN_GH_MIRROR[1]}/"
            f"{_LIUCN_GH_MIRROR[2]}/{liucn.group(1)}"
        )
        return [url, _GH_PROXY_PREFIX + gh_raw, gh_raw]
    jsdelivr = re.match(
        r"^https://cdn\.jsdelivr\.net/gh/([^/]+/[^/@]+)@([^/]+)/(.+)$", url
    )
    raw = re.match(
        r"^https://raw\.githubusercontent\.com/([^/]+/[^/]+)/([^/]+)/(.+)$", url
    )
    if jsdelivr:
        repo, branch, path = jsdelivr.groups()
        raw_url = f"https://raw.githubusercontent.com/{repo}/{branch}/{path}"
    elif raw:
        raw_url = url
    else:
        return [url]
    candidates = [_GH_PROXY_PREFIX + raw_url, raw_url]
    if jsdelivr:
        candidates.append(url)
    return list(dict.fromkeys(candidates))


def _fetch_jar(
    fetch_bytes, url: str, *, single_candidate: bool = False
) -> tuple[bytes, str]:
    """抓取 JAR 字节。

    方案E：``single_candidate=True`` 时只试首个候选（gh-proxy），
    用于连续失败 >= JAR_SINGLE_CANDIDATE_AFTER_FAILURES 的死链，
    避免 3 候选 × 超时 = 3 倍浪费。
    """
    failures = []
    candidates = _jar_fetch_candidates(url)
    if single_candidate:
        candidates = candidates[:1]
    for candidate in candidates:
        try:
            try:
                payload = fetch_bytes(
                    candidate,
                    timeout=JAR_FETCH_TIMEOUT_SECONDS,
                    max_bytes=MAX_JAR_BYTES,
                )
            except TypeError:
                payload = fetch_bytes(candidate)
            return payload, candidate
        except Exception as exc:
            # HTTP 404 是确定性结果（jar 在源上不存在），继续试 raw 只会
            # 多等 60s 超时；直接放弃后续候选。
            if isinstance(exc, urllib.error.HTTPError) and exc.code == 404:
                raise RuntimeError(
                    f"{candidate}: HTTP 404 (jar does not exist); "
                    + "; ".join(failures)
                )
            failures.append(f"{candidate}: {type(exc).__name__}: {str(exc)[:120]}")
    raise RuntimeError("; ".join(failures))


def _text_fetch_candidates(url: str) -> list[str]:
    """Rewrite GitHub raw URLs to try gh-proxy.com first (matching JAR fetch)."""
    raw = re.match(
        r"^https://raw\.githubusercontent\.com/([^/]+/[^/]+)/([^/]+)/(.+)$", url
    )
    if raw:
        return list(dict.fromkeys([_GH_PROXY_PREFIX + url, url]))
    return [url]


def _fetch_text_asset(fetch_text, url: str) -> str:
    """Fetch static text asset with GitHub mirror fallback when using default net.fetch_text."""
    if fetch_text is not net.fetch_text:
        return fetch_text(url)
    failures = []
    for candidate in _text_fetch_candidates(url):
        try:
            try:
                return fetch_text(candidate, timeout=TEXT_FETCH_TIMEOUT_SECONDS)
            except TypeError:
                return fetch_text(candidate)
        except Exception as exc:
            if isinstance(exc, urllib.error.HTTPError) and exc.code in (404, 410):
                raise RuntimeError(f"{candidate}: HTTP {exc.code} (asset does not exist)")
            failures.append(f"{candidate}: {type(exc).__name__}: {str(exc)[:120]}")
    raise RuntimeError("; ".join(failures))


def _is_private_or_loopback_host(url: str) -> bool:
    """Skip private/loopback URLs during static asset security scans."""
    try:
        host = (urlsplit(strip_md5(url)).hostname or "").lower().strip("[]")
    except ValueError:
        return False
    if not host:
        return False
    if host in {"localhost", "127.0.0.1", "::1"} or host.startswith(
        ("127.", "10.", "192.168.", "169.254.")
    ):
        return True
    m = re.match(r"^172\.(\d+)\.", host)
    if m and 16 <= int(m.group(1)) <= 31:
        return True
    return False


_TEXT_EXT = (".js", ".py", ".txt", ".json")


def _asset_type(url: str) -> str:
    path = urlsplit(strip_md5(url)).path.lower()
    for ext in (".js", ".py", ".txt", ".json", ".jar"):
        if path.endswith(ext):
            return ext[1:]
    return "txt"


def _is_dynamic_local_api(url: str) -> bool:
    """Dynamic DRPY search endpoints are connectivity evidence, not code assets."""
    try:
        parts = urlsplit(strip_md5(url))
        return (
            parts.scheme == "http"
            and parts.hostname in {"127.0.0.1", "::1"}
            and parts.port == 5757
            and parts.path.startswith("/api/")
            and not parts.username
            and not parts.password
        )
    except ValueError:
        return False


def _cooldown_window_sql() -> str:
    """SQLite datetime() 修饰符，控制跨 fingerprint 的 URL 冷却窗口。"""
    return f"-{FETCH_COOLDOWN_HOURS:g} hours"


def _ensure_url_fetch_state_table(con: sqlite3.Connection) -> None:
    """幂等确保 url_fetch_state 表存在（兼容旧测试库或未跑迁移 018 的场景）。"""
    con.execute(
        "CREATE TABLE IF NOT EXISTS url_fetch_state ("
        "effective_url TEXT NOT NULL, "
        "asset_type TEXT NOT NULL, "
        "consecutive_fails INT NOT NULL DEFAULT 0, "
        "last_status TEXT NOT NULL DEFAULT 'pending', "
        "last_error TEXT, "
        "last_attempt_at TEXT, "
        "PRIMARY KEY (effective_url, asset_type))"
    )


def _record_url_fetch_result(
    con: sqlite3.Connection,
    url: str,
    asset_type: str,
    *,
    status: str,
    error: str | None,
    now: str,
) -> None:
    """更新 URL 级真实连续失败次数：成功重置为 0，失败 +1。"""
    if status == "fetched":
        con.execute(
            "INSERT INTO url_fetch_state "
            "(effective_url, asset_type, consecutive_fails, last_status, last_error, last_attempt_at) "
            "VALUES (?, ?, 0, 'fetched', NULL, ?) "
            "ON CONFLICT(effective_url, asset_type) DO UPDATE SET "
            "consecutive_fails=0, last_status='fetched', last_error=NULL, last_attempt_at=excluded.last_attempt_at",
            (url, asset_type, now),
        )
    else:
        con.execute(
            "INSERT INTO url_fetch_state "
            "(effective_url, asset_type, consecutive_fails, last_status, last_error, last_attempt_at) "
            "VALUES (?, ?, 1, 'failed', ?, ?) "
            "ON CONFLICT(effective_url, asset_type) DO UPDATE SET "
            "consecutive_fails=url_fetch_state.consecutive_fails + 1, "
            "last_status='failed', last_error=excluded.last_error, last_attempt_at=excluded.last_attempt_at",
            (url, asset_type, error, now),
        )


def _recent_url_fetch_status(
    con: sqlite3.Connection, url: str, asset_type: str
) -> str | None:
    """查询同一 URL 在冷却窗口内是否已有成功/失败结果。

    优先使用 url_fetch_state（真实连续失败次数 + ISO 'T' 参数化时间窗口）；
    若该 URL 尚未在 url_fetch_state 中记录（如历史数据），回退读取
    dependency_asset_evidence 的最新扫描状态（同样使用 UTC ISO 比较）。
    """
    _ensure_url_fetch_state_table(con)
    ok_cutoff = utc_cutoff_iso(hours=FETCH_COOLDOWN_HOURS)
    state_row = con.execute(
        "SELECT consecutive_fails, last_status, last_attempt_at "
        "FROM url_fetch_state WHERE effective_url=? AND asset_type=?",
        (url, asset_type),
    ).fetchone()
    if state_row is not None:
        fails, status, last_at = int(state_row[0] or 0), state_row[1], str(state_row[2] or "")
        if status == "fetched" and last_at >= ok_cutoff:
            return "fetched"
        if status == "failed" and fails > 0:
            fail_cutoff = utc_cutoff_iso(hours=_fail_backoff_hours(fails))
            if last_at >= fail_cutoff:
                return "failed"
        return None

    # 回退兼容旧库中已有 dependency_asset_evidence 记录
    row = con.execute(
        "SELECT fetch_status FROM dependency_asset_evidence "
        "WHERE effective_url=? AND asset_type=? "
        "AND fetch_status='fetched' "
        "AND scanned_at >= ? "
        "LIMIT 1",
        (url, asset_type, ok_cutoff),
    ).fetchone()
    if row is not None:
        return "fetched"

    row = con.execute(
        "SELECT scanned_at FROM dependency_asset_evidence "
        "WHERE effective_url=? AND asset_type=? "
        "AND fetch_status='failed' "
        "ORDER BY scanned_at DESC LIMIT 1",
        (url, asset_type),
    ).fetchone()
    if row is None or not row[0]:
        return None
    # 旧表没有真实连续失败次数，保守按 1 次失败（24h 冷却）处理，防止共享 JAR 误退避 14 天
    if str(row[0]) >= utc_cutoff_iso(hours=_fail_backoff_hours(1)):
        return "failed"
    return None


def _fail_backoff_hours(fail_count: int) -> float:
    """按连续失败次数返回退避小时数（方案E）。

    第1次 24h / 第2次 48h / 第3次 96h / 第4次 168h / 第5次+ 336h。
    """
    idx = min(max(fail_count, 1), len(FAIL_BACKOFF_HOURS)) - 1
    return FAIL_BACKOFF_HOURS[idx]


def _url_fail_count(con: sqlite3.Connection, url: str, asset_type: str) -> int:
    """查询某 URL 的真实连续失败次数（来自 url_fetch_state）。"""
    _ensure_url_fetch_state_table(con)
    row = con.execute(
        "SELECT consecutive_fails FROM url_fetch_state "
        "WHERE effective_url=? AND asset_type=?",
        (url, asset_type),
    ).fetchone()
    if row is not None:
        return int(row[0] or 0)
    # 尚未写入 url_fetch_state 时，旧证据表最多按 1 次失败计（避免指纹数被误当成失败次数）
    legacy = con.execute(
        "SELECT 1 FROM dependency_asset_evidence "
        "WHERE effective_url=? AND asset_type=? AND fetch_status='failed' LIMIT 1",
        (url, asset_type),
    ).fetchone()
    return 1 if legacy else 0


def _prefetch_concurrent(
    urls: list[str],
    *,
    con: sqlite3.Connection,
    binary_cache: dict,
    text_cache: dict,
    summary: dict,
    deadline: float,
    fetch_bytes=net.fetch_bytes,
    fetch_text=net.fetch_text,
) -> None:
    """并发预抓取（按 host 串行、跨 host 并发、支持依赖注入与分批上限）。"""
    if not urls:
        return

    single_candidate_urls: set[str] = set()
    for u in urls:
        if _asset_type(u) != "jar":
            continue
        if _url_fail_count(con, u, "jar") >= JAR_SINGLE_CANDIDATE_AFTER_FAILURES:
            single_candidate_urls.add(u)

    def _fetch_host(host: str, host_urls: list[str]) -> list[tuple[str, str, object]]:
        out: list[tuple[str, str, object]] = []
        consecutive_fails = 0
        for u in host_urls:
            if time.monotonic() >= deadline:
                break
            if consecutive_fails >= HOST_FAIL_CIRCUIT_THRESHOLD:
                summary["skipped_host_circuit"] = summary.get("skipped_host_circuit", 0) + 1
                out.append(
                    (
                        u,
                        "jar" if _asset_type(u) == "jar" else "text",
                        RuntimeError(f"host circuit open: {host}"),
                    )
                )
                continue
            atype = _asset_type(u)
            try:
                if atype == "jar":
                    payload = _fetch_jar(
                        fetch_bytes,
                        u,
                        single_candidate=(u in single_candidate_urls),
                    )
                    out.append((u, "jar", payload))
                else:
                    payload = _fetch_text_asset(fetch_text, u)
                    out.append((u, "text", payload))
                consecutive_fails = 0
            except Exception as exc:  # noqa: BLE001 - 失败回填缓存供主线程统一持久化
                consecutive_fails += 1
                out.append((u, "jar" if atype == "jar" else "text", exc))
        return out

    # 按 SCAN_PREFETCH_BATCH 分批处理，避免同时在内存中持有上百个大 JAR
    for start in range(0, len(urls), SCAN_PREFETCH_BATCH):
        if time.monotonic() >= deadline:
            break
        batch = urls[start : start + SCAN_PREFETCH_BATCH]
        by_host: dict[str, list[str]] = {}
        for u in batch:
            host = urlsplit(u).hostname or ""
            by_host.setdefault(host, []).append(u)
        workers = max(1, min(SCAN_FETCH_WORKERS, len(by_host)))
        with ThreadPoolExecutor(max_workers=workers) as pool:
            futures = [
                pool.submit(_fetch_host, host, host_urls)
                for host, host_urls in by_host.items()
            ]
            for fut in as_completed(futures):
                try:
                    results = fut.result()
                except Exception:  # noqa: BLE001 - 单个 host 失败不影响整体
                    continue
                for u, kind, payload in results:
                    if kind == "jar":
                        binary_cache[u] = payload
                        if u in single_candidate_urls:
                            summary["jar_single_candidate_fetches"] += 1
                    else:
                        text_cache[u] = payload


def run_scan(
    db_path,
    rules_path,
    allowlist_path,
    report_path,
    *,
    fetch_text=net.fetch_text,
    fetch_bytes=net.fetch_bytes,
    now=None,
    jar_only: bool = False,
    scope: str = "all",
    fetch_deadline_seconds: float | None = None,
) -> dict:
    if assert_no_proxy():
        raise SystemExit("代理环境变量非空，安全扫描中止（需无代理）。")
    now = now or datetime.now(timezone.utc).isoformat()
    if fetch_deadline_seconds is None:
        env_dl = os.environ.get("PONYO_SCAN_FETCH_DEADLINE_SECONDS", "").strip()
        if env_dl:
            try:
                fetch_deadline_seconds = float(env_dl)
            except ValueError:
                fetch_deadline_seconds = 1800.0
        else:
            fetch_deadline_seconds = (
                min(1800.0, SCAN_FETCH_DEADLINE_SECONDS)
                if scope == "all"
                else SCAN_FETCH_DEADLINE_SECONDS
            )
    # 扫描总预算从进入 run_scan 起算，给写库/出报告留出余量。
    scan_deadline_monotonic = time.monotonic() + float(fetch_deadline_seconds)
    rules = load_rules(rules_path)
    try:
        allow_hosts = set(json.loads(Path(allowlist_path).read_text(encoding="utf-8")))
    except Exception:
        allow_hosts = set()
    # timeout 是 sqlite busy timeout：其他阶段进程写入时可等待，避免直接崩溃。
    con = db_connect(db_path, timeout=60)
    _ensure_url_fetch_state_table(con)
    if scope == "active":
        cutoff_24h = utc_cutoff_iso(hours=24)
        cutoff_7d = utc_cutoff_iso(days=7)
        active_fps: set[str] = set()
        for sql, params in (
            ("SELECT fingerprint FROM list_state WHERE state='allow' OR updated_at >= ?", (cutoff_24h,)),
            ("SELECT DISTINCT fingerprint FROM conn_probe WHERE ok=1 AND probed_at >= ?", (cutoff_7d,)),
            ("SELECT DISTINCT fingerprint FROM drpy_test_result WHERE success=1 AND tested_at >= ?", (cutoff_7d,)),
        ):
            try:
                for (afp,) in con.execute(sql, params).fetchall():
                    if afp:
                        active_fps.add(str(afp))
            except sqlite3.OperationalError:
                continue
        all_rows = con.execute("""
            SELECT n.fingerprint, n.required_urls, n.jar_md5, r.raw_json
            FROM norm_source n
            JOIN raw_source r ON n.raw_id = r.id
        """).fetchall()
        rows = [r for r in all_rows if r[0] in active_fps]
    else:
        has_list_state = con.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='list_state'"
        ).fetchone()
        if has_list_state:
            rows = con.execute("""
                SELECT n.fingerprint, n.required_urls, n.jar_md5, r.raw_json
                FROM norm_source n
                JOIN raw_source r ON n.raw_id = r.id
                LEFT JOIN list_state ls ON n.fingerprint = ls.fingerprint
                WHERE COALESCE(ls.state, 'candidate') != 'deny'
            """).fetchall()
        else:
            rows = con.execute("""
                SELECT n.fingerprint, n.required_urls, n.jar_md5, r.raw_json
                FROM norm_source n
                JOIN raw_source r ON n.raw_id = r.id
            """).fetchall()
    fps = {}
    for fp, req, jar_md5, raw_json in rows:
        fps.setdefault(
            fp,
            {
                "urls": set(),
                "jar_md5": jar_md5 or "",
                "jar_md5_by_url": {},
                "raw_json": raw_json or "",
            },
        )
        fps[fp]["urls"].update(json.loads(req or "[]"))
    has_dependency_table = con.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' "
        "AND name='dependency_asset_evidence'"
    ).fetchone()
    dependency_rows = []
    jar_local_sha: dict[tuple[str, str], str] = {}
    if has_dependency_table:
        # content_sha256 列在部分测试 fixture/旧库中不存在，需先探测列
        has_sha_col = con.execute(
            "SELECT COUNT(*) FROM pragma_table_info('dependency_asset_evidence') "
            "WHERE name='content_sha256'"
        ).fetchone()[0]
        sha_select = ",content_sha256" if has_sha_col else ",NULL"
        dependency_rows = [
            row
            for row in con.execute(
                "SELECT id,fingerprint,effective_url,asset_type,declared_md5,"
                f"resolution_status{sha_select} FROM dependency_asset_evidence"
            ).fetchall()
            if scope != "active" or row[1] in fps
        ]
        for (
            _asset_id,
            fp,
            effective_url,
            asset_type,
            declared_md5,
            _status,
            content_sha256,
        ) in dependency_rows:
            if fp not in fps:
                continue
            if effective_url:
                fps[fp]["urls"].add(effective_url)
                if asset_type == "jar":
                    fps[fp]["jar_md5_by_url"][effective_url] = declared_md5 or ""
                    if content_sha256:
                        jar_local_sha[(fp, effective_url)] = str(content_sha256).lower()
    findings = []  # (fp, url, asset_type, rule_id, severity, evidence)
    text_cache: dict[str, str] = {}
    binary_cache: dict[str, tuple[bytes, str] | Exception] = {}
    summary = {
        "scope": scope,
        "candidate_fingerprints": len(fps),
        "scanned_urls": 0,
        "fetch_errors": 0,
        "jar_assets": sum(1 for row in dependency_rows if row[3] == "jar"),
        "jar_verified": 0,
        "jar_unpinned": 0,
        "jar_review_required": 0,
        "jar_invalid": 0,
        "jar_unresolved": 0,
        "jar_fetch_errors": 0,
        "skipped_recent_failed_jar": 0,
        "skipped_recent_fetched_jar": 0,
        "skipped_recent_text": 0,
        "skipped_dynamic_urls": 0,
        "skipped_fetch_deadline": 0,
        "retained_prior_jar_results": 0,
        # 方案E：退避与候选递减统计，便于诊断预算去向
        "skipped_backoff_jar": 0,
        "skipped_backoff_text": 0,
        "skipped_host_circuit": 0,
        "jar_single_candidate_fetches": 0,
    }
    seen_issues = set()
    # 每处理一批 jar 就 commit：长事务会持写锁 90+ 分钟，阻塞同库的其他阶段
    # （probe_conn/maccms_collector 写入直接 database is locked 崩溃）。
    jar_updates = 0
    text_updates = 0
    for (
        asset_id,
        fp,
        effective_url,
        asset_type,
        _declared_md5,
        resolution_status,
        _content_sha256,
    ) in dependency_rows:
        if jar_only and asset_type != "jar":
            continue
        if effective_url and resolution_status in {
            "absolute",
            "resolved",
            "not_relative",
        }:
            continue
        summary["jar_unresolved"] += int(asset_type == "jar")
        issue_key = (
            fp,
            effective_url or f"dependency:{asset_id}",
            "dependency-unresolved",
        )
        if issue_key not in seen_issues:
            findings.append(
                (
                    fp,
                    effective_url or f"dependency:{asset_id}",
                    asset_type,
                    "dependency-unresolved",
                    "medium",
                    f"source dependency resolution status: {resolution_status}",
                )
            )
            seen_issues.add(issue_key)
        con.execute(
            "UPDATE dependency_asset_evidence SET fetch_status='not_fetchable',"
            "validation_status='unresolved',last_error=?,scanned_at=? WHERE id=?",
            (f"resolution_status={resolution_status}", now, asset_id),
        )
    con.commit()  # 立即释放写锁，后续网络抓取期间不阻塞同库其他阶段

    # 方案A：并发预抓取。
    # 先收集本轮所有待抓取 URL（跳过模板 / 动态本地 API / 已在缓存中的），
    # 按 host 分组并发抓取，结果回填 binary_cache / text_cache。
    # 后续串行循环命中缓存后不再打网络，业务逻辑完全不变。
    # 记录本轮实际扫描过的 (fp, target_url) 和 inline:raw_json 指纹，
    # 仅替换本轮实际重扫过的记录，绝不擦除因冷却/退避/预算跳过的历史安全告警。
    scanned_url_pairs: set[tuple[str, str]] = {
        (k[0], k[1]) for k in seen_issues if k[2] == "dependency-unresolved"
    }
    scanned_inline_fps: set[str] = set()
    recorded_url_states: set[tuple[str, str]] = set()

    if not jar_only:
        priority_fps: set[str] = set()
        cutoff_7d = utc_cutoff_iso(days=7)
        for sql, params in (
            ("SELECT fingerprint FROM list_state WHERE state='allow'", ()),
            ("SELECT DISTINCT fingerprint FROM conn_probe WHERE ok=1 AND probed_at >= ?", (cutoff_7d,)),
            ("SELECT DISTINCT fingerprint FROM drpy_test_result WHERE success=1 AND tested_at >= ?", (cutoff_7d,)),
        ):
            try:
                for (pfp,) in con.execute(sql, params).fetchall():
                    if pfp:
                        priority_fps.add(str(pfp))
            except sqlite3.OperationalError:
                continue

        priority_urls: list[str] = []
        other_urls: list[str] = []
        for _fp, _info in fps.items():
            target_bucket = priority_urls if _fp in priority_fps else other_urls
            for _u in sorted(_info["urls"]):
                if net.classify_url(_u) == "template":
                    continue
                if _is_dynamic_local_api(_u) or _is_private_or_loopback_host(_u):
                    continue
                if _u in binary_cache or _u in text_cache:
                    continue
                _atype = _asset_type(_u)
                # 若本地已有已批准的 JAR 物化缓存，直接跳过网络预抓取
                if _atype == "jar":
                    _local_sha = jar_local_sha.get((_fp, _u))
                    if _local_sha and (APPROVED_JAR_DIR / f"{_local_sha}.jar").is_file():
                        continue
                _prior = _recent_url_fetch_status(con, _u, _atype)
                if _prior in ("failed", "fetched"):
                    continue
                target_bucket.append(_u)
        prefetch_urls = list(dict.fromkeys(priority_urls + other_urls))
        if prefetch_urls:
            _prefetch_concurrent(
                prefetch_urls,
                con=con,
                binary_cache=binary_cache,
                text_cache=text_cache,
                summary=summary,
                deadline=scan_deadline_monotonic,
                fetch_bytes=fetch_bytes,
                fetch_text=fetch_text,
            )

    for fp, info in fps.items():
        # Scan raw_json itself
        if info["raw_json"] and not jar_only:
            scanned_inline_fps.add(fp)
            for h in match_text_rules(info["raw_json"], rules):
                issue_key = (fp, "inline:raw_json", h["rule_id"])
                if issue_key not in seen_issues:
                    findings.append(
                        (
                            fp,
                            "inline:raw_json",
                            "json",
                            h["rule_id"],
                            h["severity"],
                            h["evidence"],
                        )
                    )
                    seen_issues.add(issue_key)
        # Scan required urls
        for url in sorted(info["urls"]):
            if net.classify_url(url) == "template":
                continue
            if _is_dynamic_local_api(url) or _is_private_or_loopback_host(url):
                summary["skipped_dynamic_urls"] += 1
                continue
            atype = _asset_type(url)
            if jar_only and atype != "jar":
                continue
            try:
                if atype == "jar":
                    host = urlsplit(strip_md5(url)).hostname or ""
                    declared_md5 = info["jar_md5_by_url"].get(url, info["jar_md5"])
                    # 已批准 jar 优先读本地物化缓存，避免每轮重复下载超时
                    cached_jar = None
                    local_sha = jar_local_sha.get((fp, url))
                    if local_sha:
                        cached_path = APPROVED_JAR_DIR / f"{local_sha}.jar"
                        if cached_path.is_file():
                            cached_jar = cached_path.read_bytes()
                    if url not in binary_cache and cached_jar is not None:
                        binary_cache[url] = (cached_jar, "local:approved-assets")
                    if url not in binary_cache:
                        # 跨 fingerprint URL 冷却：任意指纹 24h 内成功/失败后都不再打网络。
                        # 本轮 binary_cache 仍优先，因此同一轮内后到的指纹会复用字节而非跳过。
                        prior_status = _recent_url_fetch_status(con, url, "jar")
                        if prior_status == "failed":
                            summary["skipped_recent_failed_jar"] += 1
                            # 方案E：区分「退避窗口内」与「普通冷却」
                            if _url_fail_count(con, url, "jar") >= 2:
                                summary["skipped_backoff_jar"] += 1
                            continue
                        if prior_status == "fetched":
                            summary["skipped_recent_fetched_jar"] += 1
                            continue
                        # 总预算用尽后停止新的网络请求；已有缓存/证据继续写报告。
                        if time.monotonic() >= scan_deadline_monotonic:
                            summary["skipped_fetch_deadline"] += 1
                            continue
                        try:
                            con.commit()  # 网络抓取前释放写锁
                            # 方案E：连续失败 >=2 次的死链只试首个候选，
                            # 避免 3 候选 × 超时 = 3 倍浪费。
                            fail_cnt = _url_fail_count(con, url, "jar")
                            binary_cache[url] = _fetch_jar(
                                fetch_bytes,
                                url,
                                single_candidate=(
                                    fail_cnt >= JAR_SINGLE_CANDIDATE_AFTER_FAILURES
                                ),
                            )
                        except Exception as fetch_exc:
                            binary_cache[url] = fetch_exc
                    cached = binary_cache[url]
                    if isinstance(cached, Exception):
                        raise cached
                    jar_bytes, fetched_url = cached
                    inspection = inspect_jar_bytes(
                        declared_md5, jar_bytes, host, allow_hosts
                    )
                    status = inspection["validation_status"]
                    summary[f"jar_{status}"] += 1
                    for finding in inspection["findings"]:
                        issue_key = (fp, url, finding["rule_id"])
                        if issue_key not in seen_issues:
                            findings.append(
                                (
                                    fp,
                                    url,
                                    atype,
                                    finding["rule_id"],
                                    finding["severity"],
                                    finding["evidence"],
                                )
                            )
                            seen_issues.add(issue_key)
                    if has_dependency_table:
                        con.execute(
                            "UPDATE dependency_asset_evidence SET fetch_status='fetched',"
                            "fetched_url=?,actual_md5=?,content_sha256=?,size_bytes=?,"
                            "archive_entry_count=?,validation_status=?,last_error=NULL,"
                            "scanned_at=? WHERE fingerprint=? AND effective_url=? "
                            "AND asset_type='jar'",
                            (
                                fetched_url,
                                inspection["actual_md5"],
                                inspection["content_sha256"],
                                inspection["size_bytes"],
                                inspection["archive_entry_count"],
                                status,
                                now,
                                fp,
                                url,
                            ),
                        )
                    if (url, "jar") not in recorded_url_states:
                        _record_url_fetch_result(
                            con, url, "jar", status="fetched", error=None, now=now
                        )
                        recorded_url_states.add((url, "jar"))
                    scanned_url_pairs.add((fp, url))
                    jar_updates += 1
                    if jar_updates % 25 == 0:
                        con.commit()
                else:
                    if url not in text_cache:
                        prior_text = _recent_url_fetch_status(con, url, atype)
                        if prior_text in ("fetched", "failed"):
                            summary["skipped_recent_text"] += 1
                            if prior_text == "failed" and _url_fail_count(
                                con, url, atype
                            ) >= 2:
                                summary["skipped_backoff_text"] += 1
                            continue
                        if time.monotonic() >= scan_deadline_monotonic:
                            summary["skipped_fetch_deadline"] += 1
                            continue
                        con.commit()  # 网络抓取前释放写锁
                        try:
                            text_cache[url] = _fetch_text_asset(fetch_text, url)
                        except Exception as fetch_exc:
                            text_cache[url] = fetch_exc
                    cached_text = text_cache[url]
                    if isinstance(cached_text, Exception):
                        raise cached_text
                    if has_dependency_table:
                        existing = con.execute(
                            "SELECT id FROM dependency_asset_evidence "
                            "WHERE fingerprint=? AND effective_url=? "
                            "AND asset_type=?",
                            (fp, url, atype),
                        ).fetchone()
                        if existing:
                            con.execute(
                                "UPDATE dependency_asset_evidence "
                                "SET fetch_status='fetched',"
                                "validation_status='scanned',last_error=NULL,"
                                "scanned_at=?,last_seen_at=? WHERE id=?",
                                (now, now, existing[0]),
                            )
                        else:
                            con.execute(
                                "INSERT INTO dependency_asset_evidence"
                                "(fingerprint,config_origin,source_field,"
                                "effective_url,asset_type,resolution_status,"
                                "fetch_status,validation_status,scanned_at,"
                                "first_seen_at,last_seen_at) "
                                "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                                (
                                    fp,
                                    "scan_security",
                                    "required_urls",
                                    url,
                                    atype,
                                    "resolved",
                                    "fetched",
                                    "scanned",
                                    now,
                                    now,
                                    now,
                                ),
                            )
                        text_updates += 1
                        if text_updates % 25 == 0:
                            con.commit()
                    if (url, atype) not in recorded_url_states:
                        _record_url_fetch_result(
                            con, url, atype, status="fetched", error=None, now=now
                        )
                        recorded_url_states.add((url, atype))
                    scanned_url_pairs.add((fp, url))
                    for h in match_text_rules(cached_text, rules):
                        issue_key = (fp, url, h["rule_id"])
                        if issue_key not in seen_issues:
                            findings.append(
                                (
                                    fp,
                                    url,
                                    atype,
                                    h["rule_id"],
                                    h["severity"],
                                    h["evidence"],
                                )
                            )
                            seen_issues.add(issue_key)
                summary["scanned_urls"] += 1
            except Exception as scan_exc:
                error_short = f"{type(scan_exc).__name__}: {str(scan_exc)[:120]}"
                error_long = f"{type(scan_exc).__name__}: {str(scan_exc)[:300]}"
                summary["fetch_errors"] += 1
                issue_key = (fp, url, "dependency-fetch-failed")
                if issue_key not in seen_issues:
                    findings.append(
                        (
                            fp,
                            url,
                            atype,
                            "dependency-fetch-failed",
                            "medium",
                            error_short,
                        )
                    )
                    seen_issues.add(issue_key)
                if (url, atype) not in recorded_url_states:
                    _record_url_fetch_result(
                        con, url, atype, status="failed", error=error_long, now=now
                    )
                    recorded_url_states.add((url, atype))
                scanned_url_pairs.add((fp, url))
                if atype == "jar" and has_dependency_table:
                    summary["jar_fetch_errors"] += 1
                    prior = con.execute(
                        "SELECT validation_status FROM dependency_asset_evidence "
                        "WHERE fingerprint=? AND effective_url=? AND asset_type='jar'",
                        (fp, url),
                    ).fetchone()
                    if prior and prior[0] in {
                        "invalid",
                        "verified",
                        "review_required",
                        "unpinned",
                    }:
                        summary["retained_prior_jar_results"] += 1
                    con.execute(
                        "UPDATE dependency_asset_evidence SET fetch_status='failed',"
                        "validation_status=CASE "
                        "WHEN validation_status IN "
                        "('invalid','verified','review_required','unpinned') "
                        "THEN validation_status ELSE 'fetch_error' END,"
                        "last_error=?,scanned_at=? "
                        "WHERE fingerprint=? AND effective_url=? AND asset_type='jar'",
                        (error_long, now, fp, url),
                    )
                elif atype != "jar" and has_dependency_table:
                    # 文本抓取失败也记录冷却，避免每轮重复 12s 超时
                    existing_text = con.execute(
                        "SELECT id FROM dependency_asset_evidence "
                        "WHERE fingerprint=? AND effective_url=? AND asset_type=?",
                        (fp, url, atype),
                    ).fetchone()
                    if existing_text:
                        con.execute(
                            "UPDATE dependency_asset_evidence "
                            "SET fetch_status='failed',last_error=?,"
                            "scanned_at=?,last_seen_at=? WHERE id=?",
                            (error_long, now, now, existing_text[0]),
                        )
                    else:
                        con.execute(
                            "INSERT INTO dependency_asset_evidence"
                            "(fingerprint,config_origin,source_field,"
                            "effective_url,asset_type,resolution_status,"
                            "fetch_status,validation_status,last_error,scanned_at,"
                            "first_seen_at,last_seen_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                            (
                                fp,
                                "scan_security",
                                "required_urls",
                                url,
                                atype,
                                "resolved",
                                "failed",
                                "fetch_error",
                                error_long,
                                now,
                                now,
                                now,
                            ),
                        )
                        text_updates += 1
                        if text_updates % 25 == 0:
                            con.commit()
    # 仅删除本轮实际重扫过的 (fingerprint, target_url) 记录，保留冷却/退避跳过的历史安全告警
    if scanned_inline_fps:
        inline_list = list(scanned_inline_fps)
        for i in range(0, len(inline_list), 400):
            chunk = inline_list[i : i + 400]
            placeholders = ",".join("?" * len(chunk))
            con.execute(
                "DELETE FROM security_finding WHERE target_url='inline:raw_json' "
                f"AND fingerprint IN ({placeholders})",
                chunk,
            )
    if scanned_url_pairs:
        if jar_only:
            con.executemany(
                "DELETE FROM security_finding "
                "WHERE fingerprint=? AND target_url=? AND asset_type='jar'",
                list(scanned_url_pairs),
            )
        else:
            con.executemany(
                "DELETE FROM security_finding WHERE fingerprint=? AND target_url=?",
                list(scanned_url_pairs),
            )
    con.executemany(
        "INSERT INTO security_finding(fingerprint,target_url,asset_type,"
        "rule_id,severity,evidence,scanned_at) VALUES(?,?,?,?,?,?,?)",
        [(f[0], f[1], f[2], f[3], f[4], f[5], now) for f in findings],
    )
    deny_fps = sorted({f[0] for f in findings if f[4] == "high"})
    for fp in deny_fps:
        con.execute(
            "INSERT OR REPLACE INTO list_state(fingerprint,state,reason,updated_at)"
            " VALUES(?,?,?,?)",
            (fp, "deny", "security:high", now),
        )
    con.commit()
    con.close()
    for sev in ("high", "medium", "low"):
        summary[sev] = sum(1 for f in findings if f[4] == sev)
    summary["deny_fps"] = deny_fps
    report = {
        "summary": summary,
        "generated_at": now,
        "findings": [
            {
                "fingerprint": f[0],
                "target_url": f[1],
                "asset_type": f[2],
                "rule_id": f[3],
                "severity": f[4],
                "evidence": f[5],
            }
            for f in sorted(
                findings, key=lambda x: {"high": 0, "medium": 1, "low": 2}[x[4]]
            )
        ],
    }
    Path(report_path).parent.mkdir(parents=True, exist_ok=True)
    Path(report_path).write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    return dict(summary)


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--db", required=True)
    p.add_argument("--rules", default="config/security_rules.json")
    p.add_argument("--allowlist", default="config/allowlist.json")
    p.add_argument("--report", default="reports/security-report.json")
    p.add_argument(
        "--jar-only",
        action="store_true",
        help="只抓取并静态验证 JAR 依赖；不执行或反编译 JAR",
    )
    p.add_argument(
        "--scope",
        choices=["all", "active"],
        default="all",
        help="active: 仅扫描 allow/新增24h/近期活跃源；all: 全量扫描",
    )
    p.add_argument(
        "--fetch-deadline",
        type=float,
        default=None,
        help="网络抓取阶段软截止秒数（预留写库与出报告时间）",
    )
    a = p.parse_args()
    print(
        json.dumps(
            run_scan(
                a.db,
                a.rules,
                a.allowlist,
                a.report,
                jar_only=a.jar_only,
                scope=a.scope,
                fetch_deadline_seconds=a.fetch_deadline,
            ),
            ensure_ascii=False,
        )
    )


if __name__ == "__main__":
    main()
