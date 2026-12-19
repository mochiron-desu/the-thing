from __future__ import annotations

import asyncio
import logging
import time
from collections import deque
from dataclasses import dataclass
from typing import Any, Deque, Dict, List, Optional

from dbus_next.aio import MessageBus
from dbus_next.constants import BusType, MessageType

from daemon.events import CollectorHealth, EventBus, NormalizedEvent

log = logging.getLogger("the_thing.notifications")


@dataclass
class NotificationEvent:
    app: str
    summary: str
    body: str
    is_teams: bool
    timestamp: float


class NotificationWatcher:
    """Listens to org.freedesktop.Notifications natively via D-Bus BecomeMonitor (zero subprocesses)."""

    def __init__(self, bus: Optional[EventBus] = None, health: Optional[CollectorHealth] = None) -> None:
        self.event_bus = bus
        self.health = health
        self.latest: Optional[NotificationEvent] = None
        self.history: Deque[NotificationEvent] = deque(maxlen=6)
        self._task: Optional[asyncio.Task[None]] = None
        self._dbus: Optional[MessageBus] = None
        self.priority_apps: List[str] = ["teams", "microsoft teams", "slack", "google chrome", "thunderbird"]
        self.teams_keywords: List[str] = ["teams", "mentioned you", "sent a message", "meeting", "call"]
        self.include_body: bool = True

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._listen_loop())

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
        if self._dbus is not None:
            try:
                self._dbus.disconnect()
            except Exception:
                pass

    def get_active(self, ttl_sec: float = 10.0) -> Optional[NotificationEvent]:
        if not self.latest:
            return None
        if (time.time() - self.latest.timestamp) > ttl_sec:
            self.latest = None
            return None
        return self.latest

    def dismiss(self) -> None:
        self.latest = None

    def recent_history(self) -> List[Dict[str, Any]]:
        out: List[Dict[str, Any]] = []
        for ev in reversed(self.history):
            safe_summary = ev.summary[:80] if (self.include_body and ev.summary) else f"{ev.app} alert"
            out.append(
                {
                    "app": ev.app,
                    "summary": safe_summary,
                    "is_teams": ev.is_teams,
                    "ts": round(ev.timestamp, 1),
                }
            )
        return out

    async def _listen_loop(self) -> None:
        backoff = 2.0
        while True:
            try:
                self._dbus = await MessageBus(bus_type=BusType.SESSION).connect()
                intro = await self._dbus.introspect("org.freedesktop.DBus", "/org/freedesktop/DBus")
                obj = self._dbus.get_proxy_object("org.freedesktop.DBus", "/org/freedesktop/DBus", intro)
                mon = obj.get_interface("org.freedesktop.DBus.Monitoring")
                await mon.call_become_monitor(["interface='org.freedesktop.Notifications',member='Notify'"], 0)

                def _on_message(msg) -> bool:
                    if (
                        msg.message_type == MessageType.METHOD_CALL
                        and msg.member == "Notify"
                        and len(msg.body) >= 5
                    ):
                        app_name = str(msg.body[0] or "")
                        summary = str(msg.body[3] or "")
                        body = str(msg.body[4] or "")
                        self._handle_notify(app_name, summary, body)
                    return False

                self._dbus.add_message_handler(_on_message)
                if self.health:
                    self.health.record_ok(0.1, "BecomeMonitor active")
                backoff = 2.0
                await self._dbus.wait_for_disconnect()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if self.health:
                    self.health.record_error(str(exc))
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2.0)

    def _handle_notify(self, app_name: str, summary: str, body: str) -> None:
        haystack = f"{app_name} {summary} {body}".lower()
        app_lower = app_name.lower()

        is_priority_app = any(p in app_lower for p in self.priority_apps)
        has_teams_kw = any(k in haystack for k in self.teams_keywords)
        is_teams = "teams" in app_lower or has_teams_kw

        if not (is_priority_app or is_teams):
            return

        safe_body = body[:200] if self.include_body else ""
        ev = NotificationEvent(
            app="Teams" if is_teams else (app_name or "Notification"),
            summary=summary[:120],
            body=safe_body,
            is_teams=is_teams,
            timestamp=time.time(),
        )
        self.latest = ev
        self.history.append(ev)
        if self.health:
            self.health.event_count += 1
            self.health.record_ok(0.1, f"last={ev.app}")
        if self.event_bus:
            self.event_bus.emit(
                NormalizedEvent(
                    "notif.received",
                    "notifications",
                    {"app": ev.app, "summary": ev.summary, "is_teams": is_teams},
                    priority=80 if is_teams else 68,
                    ttl_sec=6.0,
                )
            )
