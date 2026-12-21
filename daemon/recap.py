from __future__ import annotations

import time
import uuid
from collections import deque
from pathlib import Path
from typing import Any, Deque, Dict, List, Optional, Tuple

from daemon.events import EventBus, NormalizedEvent

MEANINGFUL_TYPES = {
    "build.failed",
    "build.succeeded",
    "test.failed",
    "test.passed",
    "agent.completed",
    "node.offline",
    "node.online",
    "node.failover",
    "fs.download_complete",
    "shell.long_completed",
    "git.commit",
    "git.push",
    "git.checkout",
    "power.full",
}


def _agent_label(data: Dict[str, Any], source: Any) -> str:
    raw = data.get("agent")
    if not raw:
        src = str(source or "").strip().lower()
        raw = "Codex" if src == "codex" else "FreeBuff" if src == "freebuff" else "Antigravity"
    return _safe_token(raw, "Antigravity")


def _safe_token(raw: Any, fallback: str) -> str:
    if not raw:
        return fallback
    name = Path(str(raw).strip().split()[0]).name
    cleaned = "".join(ch for ch in name if ch.isalnum() or ch in ("-", "_", "."))
    return cleaned[:24] or fallback


class AwayRecapTracker:
    """
    Collects meaningful, privacy-safe discrete events while GNOME `user_idle` is True
    and produces a concise deduplicated recap when the user returns.
    """

    def __init__(self, bus: EventBus, ttl_sec: float = 14.0) -> None:
        self.bus = bus
        self.ttl_sec = ttl_sec

        self._is_away: bool = False
        self._pending_unlock: bool = False
        self._away_since: float = 0.0
        self._buffer: Deque[NormalizedEvent] = deque(maxlen=48)

        self._active_recap: Optional[Dict[str, Any]] = None
        self._active_until: float = 0.0

        self.bus.subscribe(self.on_event)

    def on_event(self, event: NormalizedEvent) -> None:
        if not (self._is_away or self._pending_unlock):
            return
        if event.type in MEANINGFUL_TYPES:
            self._buffer.append(event)

    def dismiss(self) -> None:
        self._active_recap = None
        self._active_until = 0.0

    def poll(
        self,
        user_idle: bool,
        screen_locked: bool = False,
        system_suspending: bool = False,
        now: Optional[float] = None,
    ) -> Dict[str, Any]:
        ts = time.time() if now is None else now

        if user_idle:
            if not self._is_away:
                self._is_away = True
                if not self._pending_unlock:
                    self._away_since = ts
                    self._buffer.clear()
                self._pending_unlock = False
                self._active_recap = None
        else:
            if self._is_away:
                self._is_away = False
                if screen_locked or system_suspending:
                    self._pending_unlock = True
                else:
                    self._finalize(ts)
            elif self._pending_unlock and not screen_locked and not system_suspending:
                self._pending_unlock = False
                self._finalize(ts)

        if self._active_recap is not None and ts >= self._active_until:
            self._active_recap = None

        if self._active_recap is None:
            return {
                "active": False,
                "id": None,
                "away_sec": 0,
                "summary": None,
                "items": [],
            }
        return dict(self._active_recap)

    def _finalize(self, ts: float) -> None:
        away_sec = max(1, int(round(ts - self._away_since))) if self._away_since > 0 else 1
        items = self._deduplicate()
        self._buffer.clear()

        if not items:
            summary = "Welcome back! Quiet while you were away."
        else:
            top_shorts = [it["short"] for it in items[:2]]
            extra = f" (+{len(items) - 2} more)" if len(items) > 2 else ""
            summary = "While away: " + " • ".join(top_shorts) + extra

        self._active_recap = {
            "active": True,
            "id": uuid.uuid4().hex[:10],
            "away_sec": away_sec,
            "summary": summary,
            "items": [
                {
                    "kind": it["kind"],
                    "label": it["label"],
                    "count": it["count"],
                    "ts": it["ts"],
                }
                for it in items[:5]
            ],
        }
        self._active_until = ts + max(3.0, self.ttl_sec)

    def _deduplicate(self) -> List[Dict[str, Any]]:
        grouped: Dict[Tuple[str, str], Dict[str, Any]] = {}
        node_history: Dict[str, List[Tuple[str, float]]] = {}

        for ev in self._buffer:
            t = ev.type
            d = ev.data or {}

            if t in ("node.offline", "node.online"):
                node = _safe_token(d.get("node"), "peer")
                node_history.setdefault(node, []).append((t, ev.ts))
                continue

            key, prio, base_label, short_label = self._classify(t, d)
            entry = grouped.get(key)
            if entry is None:
                grouped[key] = {
                    "kind": t,
                    "prio": prio,
                    "base_label": base_label,
                    "short_base": short_label,
                    "count": 1,
                    "ts": round(ev.ts, 1),
                }
                if t == "agent.completed":
                    grouped[key]["agent"] = _agent_label(d, ev.source)
            else:
                entry["count"] += 1
                entry["ts"] = round(ev.ts, 1)
                entry["prio"] = max(entry["prio"], prio)

        for node, transitions in node_history.items():
            kinds = [k for k, _ in transitions]
            last_kind, last_ts = transitions[-1]
            if last_kind == "node.offline":
                prio = 87
                label = f"Mesh node {node} went offline"
                short = f"{node} offline"
            elif "node.offline" in kinds:
                prio = 84
                label = f"Mesh node {node} blipped and reconnected"
                short = f"{node} reconnected"
            else:
                prio = 83
                label = f"Mesh node {node} connected"
                short = f"{node} online"
            grouped[("node.status", node)] = {
                "kind": last_kind,
                "prio": prio,
                "base_label": label,
                "short_base": short,
                "count": len(transitions),
                "ts": round(last_ts, 1),
                "exact_label": True,
            }

        out: List[Dict[str, Any]] = []
        for entry in grouped.values():
            cnt = int(entry["count"])
            if entry.get("exact_label"):
                label = entry["base_label"]
                short = entry["short_base"]
            elif entry["kind"] == "agent.completed":
                ag = entry.get("agent", "Antigravity")
                label = f"{ag} finished a task" if cnt == 1 else f"{ag} finished {cnt} tasks"
                short = "Agent done" if cnt == 1 else f"Agent x{cnt}"
            elif entry["kind"] == "fs.download_complete":
                label = "Download completed" if cnt == 1 else f"{cnt} downloads completed"
                short = "1 download" if cnt == 1 else f"{cnt} downloads"
            else:
                suffix = f" (x{cnt})" if cnt > 1 else ""
                label = f"{entry['base_label']}{suffix}"
                short = f"{entry['short_base']}{suffix}"

            out.append(
                {
                    "kind": entry["kind"],
                    "prio": entry["prio"],
                    "label": label,
                    "short": short,
                    "count": cnt,
                    "ts": entry["ts"],
                }
            )

        out.sort(key=lambda x: (-int(x["prio"]), -float(x["ts"])))
        return out

    @staticmethod
    def _classify(ev_type: str, data: Dict[str, Any]) -> Tuple[Tuple[str, str], int, str, str]:
        if ev_type == "build.failed":
            tool = _safe_token(data.get("tool"), "build")
            return (("build.failed", tool), 96, f"Build failed ({tool})", f"Build failed ({tool})")
        if ev_type == "test.failed":
            tool = _safe_token(data.get("tool"), "tests")
            return (("test.failed", tool), 95, f"Tests failed ({tool})", f"Tests failed ({tool})")
        if ev_type == "build.succeeded":
            tool = _safe_token(data.get("tool"), "build")
            return (("build.succeeded", tool), 90, f"Build succeeded ({tool})", f"Build passed ({tool})")
        if ev_type == "test.passed":
            tool = _safe_token(data.get("tool"), "tests")
            return (("test.passed", tool), 89, f"Tests passed ({tool})", f"Tests passed ({tool})")
        if ev_type == "agent.completed":
            ag = _agent_label(data, "")
            return (("agent.completed", ag.lower()), 88, f"{ag} finished a task", "Agent done")
        if ev_type == "node.failover":
            to_node = _safe_token(data.get("to"), "main")
            return (("node.failover", to_node), 86, f"Mesh failed over to {to_node}", f"Mesh -> {to_node}")
        if ev_type == "fs.download_complete":
            return (("fs.download_complete", "dl"), 80, "Download completed", "Download done")
        if ev_type == "shell.long_completed":
            cmd = _safe_token(data.get("cmd"), "command")
            return (("shell.long", cmd), 74, f"Command finished ({cmd})", f"{cmd} done")
        if ev_type == "git.commit":
            return (("git.commit", "git"), 72, "Git commit recorded", "Git commit")
        if ev_type == "git.push":
            return (("git.push", "git"), 73, "Git push completed", "Git push")
        if ev_type == "git.checkout":
            return (("git.checkout", "git"), 70, "Switched Git branch", "Branch switch")
        if ev_type == "power.full":
            return (("power.full", "power"), 68, "Laptop battery charged to 100%", "Battery full")
        return ((ev_type, "other"), 60, "Activity completed", "Activity")
