from __future__ import annotations

import asyncio
import json
import logging
import time
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional

from daemon.events import CollectorHealth, EventBus, NormalizedEvent

log = logging.getLogger("the_thing.connector")

DEFAULT_CONNECTOR_URL = "http://127.0.0.1:8765/api/peer/nodes"
DEFAULT_SECRET_PATH = Path("/home/surajwork/Coding/misc/telegram-antigravity-connector/.peer_secret")


def _fetch_nodes(url: str, secret_path: Path, timeout: float = 2.5) -> Optional[Dict[str, Any]]:
    if not secret_path.is_file():
        return None
    token = secret_path.read_text(encoding="utf-8").strip()
    if not token:
        return None
    req = urllib.request.Request(url, headers={"X-Peer-Token": token})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        if resp.status != 200:
            return None
        return json.loads(resp.read().decode("utf-8", errors="replace"))


class ConnectorWatcher:
    """Polls telegram-antigravity-connector's local /api/peer/nodes endpoint."""

    def __init__(
        self,
        bus: EventBus,
        health: Optional[CollectorHealth] = None,
        url: str = DEFAULT_CONNECTOR_URL,
        secret_path: Path = DEFAULT_SECRET_PATH,
        poll_sec: float = 10.0,
    ) -> None:
        self.bus = bus
        self.health = health
        self.url = url
        self.secret_path = secret_path.expanduser()
        self.poll_sec = poll_sec

        self.available: bool = False
        self.active_node: Optional[str] = None
        self.checked_ts: Optional[float] = None
        self.nodes: List[Dict[str, Any]] = []

        self._last_heartbeat: Dict[str, float] = {}
        self._prev_online: Dict[str, bool] = {}
        self._prev_main: Optional[str] = None
        self._task: Optional[asyncio.Task[None]] = None

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._loop())

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass

    def snapshot(self, enabled: bool = True) -> Dict[str, Any]:
        if not enabled:
            return {
                "enabled": False,
                "available": False,
                "health": "disabled",
                "active_node": None,
                "online_count": 0,
                "total_count": 0,
                "checked_ts": None,
                "nodes": [],
            }
        total = len(self.nodes)
        online_cnt = sum(1 for n in self.nodes if n.get("online")) if self.available else 0
        if not self.available or total == 0:
            health = "unavailable"
        elif online_cnt == 0:
            health = "offline"
        elif online_cnt < total:
            health = "degraded"
        elif any(n.get("online") and not n.get("in_sync", True) for n in self.nodes):
            health = "out_of_sync"
        else:
            health = "healthy"
        return {
            "enabled": True,
            "available": self.available,
            "health": health,
            "active_node": self.active_node if self.available else None,
            "online_count": online_cnt,
            "total_count": total,
            "checked_ts": self.checked_ts,
            "nodes": list(self.nodes) if self.available else [],
        }

    def _apply_payload(self, data: Dict[str, Any], now: Optional[float] = None) -> None:
        ts = round(time.time() if now is None else now, 1)
        raw_nodes = data.get("nodes") or []
        slim_nodes: List[Dict[str, Any]] = []
        cur_online: Dict[str, bool] = {}
        cur_main: Optional[str] = None

        for n in raw_nodes:
            name = str(n.get("name") or "")
            if not name:
                continue
            online = bool(n.get("online", False))
            is_main = bool(n.get("is_telegram_main", False))
            if is_main:
                cur_main = name
            if online:
                self._last_heartbeat[name] = ts
            sync_info = n.get("sync_comparison") or {}
            in_sync = bool(sync_info.get("is_synced", True)) if sync_info else True
            if not online:
                sync_status = "offline"
            elif in_sync:
                sync_status = "synced"
            else:
                sync_status = str(sync_info.get("status") or "out_of_sync")
            plugged = n.get("power_plugged")
            ver = str(n.get("version_str") or n.get("version") or "").strip() or None

            cur_online[name] = online
            slim_nodes.append(
                {
                    "name": name,
                    "label": str(n.get("label") or name),
                    "os": str(n.get("os") or name).lower(),
                    "online": online,
                    "role": str(n.get("role") or ("main" if is_main else "standby")),
                    "is_main": is_main,
                    "latency_ms": round(float(n["latency_ms"]), 1) if n.get("latency_ms") is not None else None,
                    "cpu_percent": round(float(n["cpu_percent"]), 1) if n.get("cpu_percent") is not None else None,
                    "battery": int(round(float(n["battery"]))) if n.get("battery") is not None else None,
                    "power_plugged": plugged if isinstance(plugged, bool) else None,
                    "in_sync": in_sync,
                    "sync_status": sync_status,
                    "version": ver,
                    "last_heartbeat_ts": self._last_heartbeat.get(name),
                }
            )

        # Emit discrete events only after initial baseline
        if self._prev_online:
            for name, online in cur_online.items():
                if name in self._prev_online and self._prev_online[name] != online:
                    ev = "node.online" if online else "node.offline"
                    self.bus.emit(
                        NormalizedEvent(ev, "connector", {"node": name, "online": online}, priority=72, ttl_sec=5.0),
                        dedup_window_sec=2.0,
                    )
            if self._prev_main and cur_main and cur_main != self._prev_main:
                self.bus.emit(
                    NormalizedEvent(
                        "node.failover",
                        "connector",
                        {"from": self._prev_main, "to": cur_main},
                        priority=78,
                        ttl_sec=6.0,
                    ),
                    dedup_window_sec=2.0,
                )

        self._prev_online = cur_online
        self._prev_main = cur_main
        self.available = True
        self.checked_ts = ts
        self.active_node = data.get("active_node")
        self.nodes = slim_nodes

    async def _loop(self) -> None:
        while True:
            t0 = time.perf_counter()
            try:
                data = await asyncio.to_thread(_fetch_nodes, self.url, self.secret_path)
                if data and data.get("ok"):
                    self._apply_payload(data)
                    if self.health:
                        online_cnt = sum(1 for n in self.nodes if n["online"])
                        self.health.record_ok(
                            (time.perf_counter() - t0) * 1000.0,
                            f"{online_cnt}/{len(self.nodes)} online",
                        )
                else:
                    self.available = False
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                self.available = False
                if self.health:
                    self.health.record_error(str(exc))
            await asyncio.sleep(self.poll_sec)
