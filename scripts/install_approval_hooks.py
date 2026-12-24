#!/usr/bin/env python3
"""Install, remove, or inspect The Thing approval hooks for Codex, Claude Code and Antigravity.

Usage:
    python scripts/install_approval_hooks.py status
    python scripts/install_approval_hooks.py install --source codex
    python scripts/install_approval_hooks.py install            # all
    python scripts/install_approval_hooks.py remove --source all
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from daemon.config import ConfigStore  # noqa: E402
from daemon.watchers.approvals import configure_hook, hook_status  # noqa: E402

SOURCES = ("codex", "claude", "antigravity")


def main() -> int:
    parser = argparse.ArgumentParser(description="Manage The Thing AI approval hooks")
    parser.add_argument("action", choices=("status", "install", "remove"))
    parser.add_argument("--source", default="all", choices=("all",) + SOURCES)
    args = parser.parse_args()

    cfg = ConfigStore(ROOT / "config.yaml")
    cfg.reload_if_changed()
    appr = cfg.data.get("approvals", {})
    port = int(appr.get("port", 27192))
    timeout = float(appr.get("timeout_sec", 120.0))

    if args.action == "status":
        print(json.dumps(hook_status(port), indent=2))
        return 0

    install = args.action == "install"
    targets = SOURCES if args.source == "all" else (args.source,)
    results = []
    for src in targets:
        try:
            results.append(configure_hook(src, install=install, port=port, timeout_sec=timeout))
        except Exception as exc:
            results.append({"source": src, "error": str(exc)})
    print(json.dumps(results, indent=2))
    if install:
        print(
            "\nHooks installed. Keep the daemon running while you work. "
            "Restart any open agent session so it reloads its hooks. "
            "Without a connected phone (or on a timeout), hooks fail open to the agent's own prompt.",
            file=sys.stderr,
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
