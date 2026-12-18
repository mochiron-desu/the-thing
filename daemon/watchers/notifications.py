from __future__ import annotations

import asyncio
import re
import time
from dataclasses import dataclass
from typing import List, Optional


@dataclass
class NotificationEvent:
    app: str
    summary: str
    body: str
    is_teams: bool
    timestamp: float


_STRING_RE = re.compile(r'^\s*string\s+"(.*)"\s*$')


class NotificationWatcher:
    """Listens to org.freedesktop.Notifications via dbus-monitor."""

    def __init__(self) -> None:
        self.latest: Optional[NotificationEvent] = None
        self._task: Optional[asyncio.Task[None]] = None
        self._proc: Optional[asyncio.subprocess.Process] = None
        self.priority_apps: List[str] = ["teams", "microsoft teams", "slack", "google chrome"]
        self.teams_keywords: List[str] = ["teams", "mentioned you", "sent a message", "meeting", "call"]

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._listen_loop())

    async def stop(self) -> None:
        if self._proc and self._proc.returncode is None:
            self._proc.terminate()
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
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

    async def _listen_loop(self) -> None:
        while True:
            try:
                self._proc = await asyncio.create_subprocess_exec(
                    "dbus-monitor",
                    "--session",
                    "interface='org.freedesktop.Notifications',member='Notify'",
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                assert self._proc.stdout is not None
                collecting = False
                strings: List[str] = []

                while True:
                    raw = await self._proc.stdout.readline()
                    if not raw:
                        break
                    line = raw.decode("utf-8", errors="replace").rstrip("\n")

                    if "member=Notify" in line:
                        collecting = True
                        strings = []
                        continue

                    if not collecting:
                        continue

                    m = _STRING_RE.match(line)
                    if m:
                        strings.append(m.group(1))
                        # Notify args: app_name(0), replaces_id(uint), app_icon(1), summary(2), body(3)
                        if len(strings) >= 4:
                            app_name = strings[0]
                            summary = strings[2]
                            body = strings[3]
                            self._handle_notify(app_name, summary, body)
                            collecting = False
                    elif line.startswith("method call") or line.startswith("signal"):
                        collecting = False

                await self._proc.wait()
            except asyncio.CancelledError:
                raise
            except Exception:
                pass
            await asyncio.sleep(3.0)

    def _handle_notify(self, app_name: str, summary: str, body: str) -> None:
        haystack = f"{app_name} {summary} {body}".lower()
        app_lower = app_name.lower()

        is_priority_app = any(p in app_lower for p in self.priority_apps)
        has_teams_kw = any(k in haystack for k in self.teams_keywords)
        is_teams = "teams" in app_lower or has_teams_kw

        if not (is_priority_app or is_teams):
            return

        self.latest = NotificationEvent(
            app="Teams" if is_teams else (app_name or "Notification"),
            summary=summary[:120],
            body=body[:200],
            is_teams=is_teams,
            timestamp=time.time(),
        )
