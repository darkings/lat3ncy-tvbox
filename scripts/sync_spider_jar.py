#!/usr/bin/env python3
"""Automated static security audit and fail-closed self-hosting for spider.jar.

Never loads, executes, or decompiles the JAR. Validates ZIP/JAR structure,
checks for unexpected native binaries / path traversal / malicious strings,
guards against abrupt size drift, and atomically stages approved builds under
``data/approved-assets/jar/`` before optionally updating ``subscription/ponyo.json``.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import re
import shutil
import tempfile
import zipfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from ponyo_source_manager.core import net
from ponyo_source_manager.core.alerts import send_webhook_alert
from ponyo_source_manager.core.common import DATA_DIR, PONYO_ROOT, REPORT_DIR

DEFAULT_UPSTREAM_URLS = (
    "https://raw.githubusercontent.com/qist/tvbox/master/jar/spider.jar",
    "https://ghfast.top/https://raw.githubusercontent.com/qist/tvbox/master/jar/spider.jar",
    "https://github.allproxy.dpdns.org/https://raw.githubusercontent.com/qist/tvbox/master/jar/spider.jar",
)
SELF_HOSTED_URL = "https://api.ponyo.fun/assets/jar/spider.jar"

MAX_JAR_BYTES = 16 * 1024 * 1024
MAX_JAR_ENTRIES = 5000
MAX_JAR_UNCOMPRESSED_BYTES = 64 * 1024 * 1024
MAX_COMPRESSION_RATIO = 1000.0
MAX_SIZE_DRIFT_RATIO = 0.60

BLOCKED_EMBEDDED_SUFFIXES = (".so", ".apk", ".exe", ".dll")

MALICIOUS_PATTERNS: tuple[tuple[str, re.Pattern[bytes]], ...] = (
    ("crypto-miner", re.compile(rb"stratum\+tcp://", re.I)),
    ("remote-shell-pipe", re.compile(rb"(?:curl|wget)[^\r\n]{0,160}\|\s*(?:ba)?sh\b", re.I)),
    ("accessibility-abuse", re.compile(rb"BIND_ACCESSIBILITY_SERVICE")),
    ("sms-send-abuse", re.compile(rb"android\.permission\.SEND_SMS")),
    ("root-shell-exec", re.compile(rb"\bsu\s+-c\b")),
    ("runtime-sh-exec", re.compile(rb"Runtime\.exec\([\"']/system/bin/sh")),
)


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def _is_unsafe_zip_entry(filename: str) -> bool:
    name = filename.replace("\\", "/")
    if name.startswith("/") or "\x00" in name:
        return True
    if re.match(r"^[A-Za-z]:", name):
        return True
    parts = [part for part in name.split("/") if part]
    return ".." in parts


def audit_spider_jar(
    jar_bytes: bytes,
    *,
    previous_size: int | None = None,
) -> dict[str, Any]:
    """Run fail-closed static checks on raw spider.jar bytes."""
    actual_md5 = hashlib.md5(jar_bytes).hexdigest()
    content_sha256 = hashlib.sha256(jar_bytes).hexdigest()
    size_bytes = len(jar_bytes)
    findings: list[dict[str, str]] = []

    if size_bytes == 0:
        findings.append({"rule_id": "jar-empty", "severity": "high", "evidence": "0 bytes"})
    elif size_bytes > MAX_JAR_BYTES:
        findings.append(
            {
                "rule_id": "jar-oversized",
                "severity": "high",
                "evidence": f"size={size_bytes} > {MAX_JAR_BYTES}",
            }
        )

    if not jar_bytes.startswith((b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08")):
        findings.append(
            {
                "rule_id": "jar-invalid-format",
                "severity": "high",
                "evidence": "not a ZIP/JAR magic header",
            }
        )
        return {
            "approved": False,
            "decision": "rejected",
            "actual_md5": actual_md5,
            "content_sha256": content_sha256,
            "size_bytes": size_bytes,
            "entry_count": 0,
            "has_dex": False,
            "findings": findings,
        }

    try:
        archive = zipfile.ZipFile(io.BytesIO(jar_bytes))
    except (zipfile.BadZipFile, OSError) as exc:
        findings.append(
            {
                "rule_id": "jar-invalid-archive",
                "severity": "high",
                "evidence": f"ZIP parse error: {type(exc).__name__}",
            }
        )
        return {
            "approved": False,
            "decision": "rejected",
            "actual_md5": actual_md5,
            "content_sha256": content_sha256,
            "size_bytes": size_bytes,
            "entry_count": 0,
            "has_dex": False,
            "findings": findings,
        }

    with archive:
        entries = archive.infolist()
        uncompressed = sum(max(0, int(e.file_size)) for e in entries)
        compressed = sum(max(0, int(e.compress_size)) for e in entries)

        if len(entries) > MAX_JAR_ENTRIES or uncompressed > MAX_JAR_UNCOMPRESSED_BYTES:
            findings.append(
                {
                    "rule_id": "jar-archive-bomb",
                    "severity": "high",
                    "evidence": f"entries={len(entries)} uncompressed={uncompressed}",
                }
            )
        elif compressed and (uncompressed / compressed) > MAX_COMPRESSION_RATIO:
            findings.append(
                {
                    "rule_id": "jar-suspicious-compression",
                    "severity": "high",
                    "evidence": f"ratio={uncompressed / compressed:.1f}",
                }
            )

        if any(e.flag_bits & 0x1 for e in entries):
            findings.append(
                {
                    "rule_id": "jar-encrypted-entry",
                    "severity": "high",
                    "evidence": "archive contains encrypted entry",
                }
            )

        unsafe_paths = sorted({e.filename for e in entries if _is_unsafe_zip_entry(e.filename)})
        if unsafe_paths:
            findings.append(
                {
                    "rule_id": "jar-path-traversal",
                    "severity": "high",
                    "evidence": ", ".join(unsafe_paths[:5]),
                }
            )

        blocked_bins = sorted(
            {
                e.filename
                for e in entries
                if e.filename.lower().endswith(BLOCKED_EMBEDDED_SUFFIXES)
            }
        )
        if blocked_bins:
            findings.append(
                {
                    "rule_id": "jar-embedded-binary",
                    "severity": "high",
                    "evidence": ", ".join(blocked_bins[:5]),
                }
            )

        has_dex = any(e.filename.lower().endswith(".dex") for e in entries)
        has_java = any(
            e.filename.upper() == "META-INF/MANIFEST.MF" or e.filename.lower().endswith(".class")
            for e in entries
        )
        if not has_dex and not has_java:
            findings.append(
                {
                    "rule_id": "jar-missing-bytecode",
                    "severity": "high",
                    "evidence": "no classes.dex, .class, or MANIFEST.MF found",
                }
            )

        # Static signature scan over decompressed DEX/manifest/text entries
        total_scanned = 0
        for entry in entries:
            lower = entry.filename.lower()
            if not lower.endswith((".dex", ".mf", ".xml", ".json", ".txt", ".properties", ".js")):
                continue
            if entry.file_size <= 0 or total_scanned + entry.file_size > MAX_JAR_UNCOMPRESSED_BYTES:
                continue
            try:
                blob = archive.read(entry)
            except Exception as exc:
                findings.append(
                    {
                        "rule_id": "jar-entry-read-error",
                        "severity": "high",
                        "evidence": f"{entry.filename}: {type(exc).__name__}",
                    }
                )
                break
            total_scanned += len(blob)
            for rule_id, pattern in MALICIOUS_PATTERNS:
                if pattern.search(blob):
                    findings.append(
                        {
                            "rule_id": rule_id,
                            "severity": "high",
                            "evidence": f"matched in {entry.filename}",
                        }
                    )

    if previous_size and previous_size > 0:
        drift = abs(size_bytes - previous_size) / previous_size
        if drift > MAX_SIZE_DRIFT_RATIO:
            findings.append(
                {
                    "rule_id": "jar-size-drift",
                    "severity": "high",
                    "evidence": f"size={size_bytes} previous={previous_size} drift={drift:.1%}",
                }
            )

    approved = not any(f["severity"] == "high" for f in findings)
    return {
        "approved": approved,
        "decision": "approved" if approved else "rejected",
        "actual_md5": actual_md5,
        "content_sha256": content_sha256,
        "size_bytes": size_bytes,
        "entry_count": len(entries),
        "has_dex": has_dex,
        "findings": findings,
    }


def _fetch_upstream_jar(urls: tuple[str, ...]) -> tuple[bytes, str]:
    errors: list[str] = []
    for url in urls:
        try:
            data = net.fetch_bytes(url, timeout=45.0, max_bytes=MAX_JAR_BYTES + 1)
            if data:
                return data, url
            errors.append(f"{url}: empty response")
        except Exception as exc:
            errors.append(f"{url}: {type(exc).__name__}: {exc}")
    raise RuntimeError("all upstream spider.jar routes failed: " + "; ".join(errors))


def _atomic_write(target: Path, data: bytes, mode: int = 0o644) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{target.name}.", dir=target.parent)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
        try:
            os.chmod(tmp_name, mode)
        except OSError:
            pass
        Path(tmp_name).replace(target)
    except Exception:
        Path(tmp_name).unlink(missing_ok=True)
        raise


def _update_spider_in_json(config_path: Path, spider_value: str) -> bool:
    if not config_path.is_file():
        return False
    doc = json.loads(config_path.read_text(encoding="utf-8"))
    if not isinstance(doc, dict):
        return False
    if doc.get("spider") == spider_value:
        return False
    doc["spider"] = spider_value
    _atomic_write(
        config_path,
        (json.dumps(doc, ensure_ascii=False, indent=2) + "\n").encode("utf-8"),
    )
    return True


def sync_spider_jar(
    *,
    local_file: str | Path | None = None,
    upstream_urls: tuple[str, ...] = DEFAULT_UPSTREAM_URLS,
    asset_dir: str | Path = DATA_DIR / "approved-assets" / "jar",
    report_path: str | Path = REPORT_DIR / "spider-jar-audit.json",
    update_subscription: bool = False,
    subscription_path: str | Path = PONYO_ROOT / "subscription" / "ponyo.json",
    sync_assets_path: str | Path | None = None,
) -> dict[str, Any]:
    """Fetch, statically audit, atomically stage, and optionally publish spider.jar."""
    target_dir = Path(asset_dir)
    current_jar = target_dir / "spider.jar"
    previous_size = current_jar.stat().st_size if current_jar.is_file() else None

    if local_file is not None:
        src_path = Path(local_file)
        jar_bytes = src_path.read_bytes()
        source_label = f"local:{src_path}"
    else:
        jar_bytes, source_label = _fetch_upstream_jar(upstream_urls)

    audit = audit_spider_jar(jar_bytes, previous_size=previous_size)
    report: dict[str, Any] = {
        "generated_at": _now_iso(),
        "source": source_label,
        "staged": False,
        "subscription_updated": False,
        **audit,
    }

    if audit["approved"]:
        md5 = audit["actual_md5"]
        versioned = target_dir / f"spider.{md5}.jar"
        _atomic_write(versioned, jar_bytes)
        _atomic_write(current_jar, jar_bytes)
        report["staged"] = True
        report["staged_path"] = str(current_jar)
        report["versioned_path"] = str(versioned)
        spider_value = f"{SELF_HOSTED_URL};md5;{md5}"
        report["spider_value"] = spider_value

        if update_subscription:
            sub_path = Path(subscription_path)
            report["subscription_updated"] = _update_spider_in_json(sub_path, spider_value)
            if sync_assets_path:
                assets_file = Path(sync_assets_path)
                assets_file.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(sub_path, assets_file)
                report["assets_synced"] = str(assets_file)

    out_report = Path(report_path)
    _atomic_write(
        out_report,
        (json.dumps(report, ensure_ascii=False, indent=2) + "\n").encode("utf-8"),
    )
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description="自动静态审核并自托管 spider.jar")
    parser.add_argument("--local-file", default=None, help="直接审核本地 JAR 文件")
    parser.add_argument("--asset-dir", default=str(DATA_DIR / "approved-assets" / "jar"))
    parser.add_argument("--report", default=str(REPORT_DIR / "spider-jar-audit.json"))
    parser.add_argument("--update-subscription", action="store_true")
    parser.add_argument(
        "--subscription", default=str(PONYO_ROOT / "subscription" / "ponyo.json")
    )
    parser.add_argument("--sync-assets", default=None)
    args = parser.parse_args()

    report = sync_spider_jar(
        local_file=args.local_file,
        asset_dir=args.asset_dir,
        report_path=args.report,
        update_subscription=args.update_subscription,
        subscription_path=args.subscription,
        sync_assets_path=args.sync_assets,
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if not report["approved"]:
        findings = ", ".join(
            f"{f.get('rule_id')}: {f.get('evidence')}"
            for f in (report.get("findings") or [])[:5]
        )
        send_webhook_alert(
            "spider.jar 自动审核拒绝",
            f"source={report.get('source')}\nmd5={report.get('actual_md5')}\nfindings={findings}",
            level="error",
        )
        raise SystemExit(2)


if __name__ == "__main__":
    main()
