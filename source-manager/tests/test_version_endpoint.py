from __future__ import annotations

import asyncio
import json
from pathlib import Path

import pytest
from fastapi import HTTPException

from ponyo_source_manager.api import children


def test_version_json_endpoint_returns_manifest_no_store(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    manifest = {
        "version_code": 202612251,
        "version_name": "Ponyo-20261225-jx3.0.3",
        "apk_url": "https://github.com/darkings/lat3ncy-tvbox/releases/latest",
        "sha256": "0" * 64,
        "notes": "test",
        "force": False,
    }
    target = tmp_path / "version.json"
    target.write_text(json.dumps(manifest), encoding="utf-8")
    monkeypatch.setattr(children, "SUB_DIR", tmp_path)

    resp = asyncio.run(children.app_version_manifest())
    assert resp.status_code == 200
    assert resp.headers.get("cache-control") == "no-store"
    assert Path(resp.path) == target


def test_version_json_endpoint_404_when_missing(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(children, "SUB_DIR", tmp_path)

    with pytest.raises(HTTPException) as exc:
        asyncio.run(children.app_version_manifest())
    assert exc.value.status_code == 404
