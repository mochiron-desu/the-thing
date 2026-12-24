#!/usr/bin/env python3
"""Mint a one-time Wi-Fi pairing link from the running The Thing daemon.

Usage:
    python scripts/pair_wifi.py
    python scripts/pair_wifi.py --json

Paste the printed link into The Thing app: Customize -> Connection -> Pairing link.
"""
from __future__ import annotations

import argparse
import asyncio
import json
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

import websockets  # noqa: E402

from daemon.config import ConfigStore  # noqa: E402


async def fetch_pairing(host: str, port: int) -> dict:
    uri = f"ws://{host}:{port}"
    async with websockets.connect(uri, open_timeout=3.0) as ws:
        await ws.send(json.dumps({"cmd": "pairing_code"}))
        while True:
            raw = await asyncio.wait_for(ws.recv(), timeout=5.0)
            msg = json.loads(raw)
            if msg.get("type") == "pairing":
                return msg
            if msg.get("type") == "error":
                raise RuntimeError(str(msg.get("error")))


def main() -> int:
    parser = argparse.ArgumentParser(description="Create a one-time Wi-Fi pairing link")
    parser.add_argument("--json", action="store_true", help="Print raw JSON only")
    args = parser.parse_args()

    cfg = ConfigStore(ROOT / "config.yaml")
    cfg.reload_if_changed()
    try:
        info = asyncio.run(fetch_pairing(cfg.host, cfg.port))
    except Exception as exc:
        print(f"Could not get a pairing code from the daemon: {exc}", file=sys.stderr)
        return 1

    if args.json:
        print(json.dumps(info, indent=2))
        return 0

    print(f"Pairing link (one-time, expires in {int(info.get('ttl_sec', 300))}s):\n")
    print(info["link"])
    print(f"\nCode:        {info['code']}")
    print(f"Check:       {info['check']}  (must match on the phone)")
    print(f"Fingerprint: {info['fingerprint']}")
    print(f"Hosts:       {', '.join(info.get('hosts', []))}")
    print(f"Port:        {info['port']}")
    if shutil.which("qrencode"):
        try:
            subprocess.run(["qrencode", "-t", "ANSIUTF8", info["link"]], check=False)
        except Exception:
            pass
    print("\nOpen The Thing -> Customize -> Connection, paste the link, and tap Pair over Wi-Fi.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
