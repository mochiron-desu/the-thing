#!/usr/bin/env python3
"""Inspect and manage trusted USB phones for The Thing.

Usage:
    python scripts/adb_trust.py list
    python scripts/adb_trust.py trust <serial>
    python scripts/adb_trust.py ignore <serial>
    python scripts/adb_trust.py untrust <serial>
"""
from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from daemon.config import ConfigStore  # noqa: E402


def _trust_path(cfg: ConfigStore) -> Path:
    raw = str(cfg.data.get("server", {}).get("adb_trust_path", "~/.config/the-thing/trusted_usb.json"))
    return Path(raw).expanduser()


def _load(path: Path) -> dict:
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(raw, dict):
            return {
                "trusted": [str(s) for s in raw.get("trusted", []) if s],
                "ignored": [str(s) for s in raw.get("ignored", []) if s],
            }
    except Exception:
        pass
    return {"trusted": [], "ignored": []}


def _save(path: Path, data: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    tmp.chmod(0o600)
    tmp.replace(path)


def _connected() -> list[str]:
    try:
        out = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=5).stdout
    except Exception:
        return []
    serials = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    return serials


def main() -> int:
    parser = argparse.ArgumentParser(description="Manage trusted USB phones")
    parser.add_argument("action", choices=("list", "trust", "ignore", "untrust"))
    parser.add_argument("serial", nargs="?")
    args = parser.parse_args()

    cfg = ConfigStore(ROOT / "config.yaml")
    cfg.reload_if_changed()
    path = _trust_path(cfg)
    data = _load(path)

    if args.action == "list":
        connected = _connected()
        pending = [s for s in connected if s not in data["trusted"] and s not in data["ignored"]]
        print(json.dumps({
            "path": str(path),
            "require_trust": bool(cfg.data.get("server", {}).get("adb_require_trust", True)),
            "connected": connected,
            "pending": pending,
            "trusted": data["trusted"],
            "ignored": data["ignored"],
        }, indent=2))
        return 0

    serial = (args.serial or "").strip()
    if not serial:
        print("Serial is required.", file=sys.stderr)
        return 2
    if args.action == "trust":
        if serial not in data["trusted"]:
            data["trusted"].append(serial)
            data["trusted"].sort()
        data["ignored"] = [s for s in data["ignored"] if s != serial]
    elif args.action == "ignore":
        if serial not in data["ignored"]:
            data["ignored"].append(serial)
            data["ignored"].sort()
        data["trusted"] = [s for s in data["trusted"] if s != serial]
    elif args.action == "untrust":
        data["trusted"] = [s for s in data["trusted"] if s != serial]
        data["ignored"] = [s for s in data["ignored"] if s != serial]
    _save(path, data)
    print(json.dumps({"ok": True, "path": str(path), **data}, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
