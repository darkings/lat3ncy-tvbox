#!/usr/bin/env python3
"""Optional webhook alerting helper (never raises or blocks main jobs)."""

from __future__ import annotations

import json
import os
import urllib.request
from typing import Any


def send_webhook_alert(
    title: str,
    body: str,
    *,
    level: str = "warning",
    webhook_url: str | None = None,
    timeout: float = 8.0,
) -> bool:
    """Send a JSON alert to ``PONYO_ALERT_WEBHOOK_URL`` when configured.

    Payload is compatible with generic webhooks as well as Feishu/DingTalk text hooks.
    Returns True only when the webhook responded with HTTP 2xx.
    """
    url = str(webhook_url if webhook_url is not None else os.environ.get("PONYO_ALERT_WEBHOOK_URL", "")).strip()
    if not url or not url.startswith(("http://", "https://")):
        return False

    text = f"[{level.upper()}] {title}\n{body}".strip()
    payload: dict[str, Any] = {
        "level": level,
        "title": title,
        "text": text,
        "msg_type": "text",
        "content": {"text": text},
    }
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=data,
        headers={"Content-Type": "application/json; charset=utf-8"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return 200 <= int(getattr(resp, "status", 0)) < 300
    except Exception:
        return False
