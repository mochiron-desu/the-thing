from __future__ import annotations

import asyncio
import json
import logging
import signal
from pathlib import Path
from typing import Set

import websockets
from websockets.asyncio.server import ServerConnection

from daemon.adb_bridge import AdbBridge
from daemon.config import ConfigStore
from daemon.state_engine import build_state_payload
from daemon.watchers.antigravity import inspect_antigravity
from daemon.watchers.media import MediaWatcher
from daemon.watchers.notifications import NotificationWatcher
from daemon.watchers.system import poll_system
from daemon.watchers.weather import WeatherWatcher

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
log = logging.getLogger("the_thing")


class TheThingDaemon:
    def __init__(self, config_path: Path) -> None:
        self.cfg = ConfigStore(config_path)
        self.cfg.reload_if_changed()
        auto_launch = bool(self.cfg.data["server"].get("adb_auto_launch", True))
        self.adb = AdbBridge(self.cfg.port, auto_launch=auto_launch)
        self.media = MediaWatcher()
        self.notifs = NotificationWatcher()
        self.weather = WeatherWatcher()
        self.clients: Set[ServerConnection] = set()
        self.last_payload_json: str = ""
        self._stop_event = asyncio.Event()

    def _sync_notif_filters(self) -> None:
        ncfg = self.cfg.data.get("notifications", {})
        self.notifs.priority_apps = [s.lower() for s in ncfg.get("priority_apps", [])]
        self.notifs.teams_keywords = [s.lower() for s in ncfg.get("teams_keywords", [])]

    async def handle_client(self, ws: ServerConnection) -> None:
        self.clients.add(ws)
        log.info("Phone connected (%d total)", len(self.clients))
        try:
            if self.last_payload_json:
                await ws.send(self.last_payload_json)
            async for raw in ws:
                await self._handle_command(ws, raw)
        except websockets.ConnectionClosed:
            pass
        finally:
            self.clients.discard(ws)
            log.info("Phone disconnected (%d total)", len(self.clients))

    async def _handle_command(self, ws: ServerConnection, raw: str | bytes) -> None:
        try:
            msg = json.loads(raw)
        except Exception:
            return
        cmd = msg.get("cmd")
        if cmd == "ping":
            await ws.send(json.dumps({"type": "pong"}))
        elif cmd == "media":
            action = str(msg.get("action", ""))
            await self.media.control(action)
        elif cmd == "dismiss_notif":
            self.notifs.dismiss()

    async def broadcast(self, payload_json: str) -> None:
        if not self.clients:
            return
        dead: list[ServerConnection] = []
        for ws in list(self.clients):
            try:
                await ws.send(payload_json)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.clients.discard(ws)

    async def poll_loop(self) -> None:
        adb_tick = 0
        while not self._stop_event.is_set():
            if self.cfg.reload_if_changed():
                log.info("Reloaded config.yaml")
                self._sync_notif_filters()

            if self.cfg.adb_auto_reverse and adb_tick % 3 == 0:
                await self.adb.sync_once()
            adb_tick += 1

            agy_cfg = self.cfg.data.get("antigravity", {})
            agy = inspect_antigravity(
                watch_dirs=self.cfg.antigravity_dirs,
                active_window_sec=float(agy_cfg.get("active_window_sec", 8.0)),
                approval_stall_sec=float(agy_cfg.get("approval_stall_sec", 6.0)),
            )

            media_cfg = self.cfg.data.get("media", {})
            media = await self.media.poll(
                detect_raw_audio=bool(media_cfg.get("detect_raw_audio", True)),
            )

            notif_ttl = float(self.cfg.data.get("notifications", {}).get("bubble_ttl_sec", 10.0))
            notif = self.notifs.get_active(ttl_sec=notif_ttl)

            sys_cfg = self.cfg.data.get("system", {})
            sys_status = await poll_system(
                detect_screen_lock=bool(sys_cfg.get("detect_screen_lock", True)),
            )
            weather = await self.weather.get()

            payload = build_state_payload(self.cfg, agy, media, notif, sys_status, weather)
            encoded = json.dumps(payload, separators=(",", ":"))
            self.last_payload_json = encoded
            await self.broadcast(encoded)

            try:
                await asyncio.wait_for(self._stop_event.wait(), timeout=self.cfg.poll_interval)
            except asyncio.TimeoutError:
                pass

    async def run(self) -> None:
        self._sync_notif_filters()
        self.notifs.start()
        if self.cfg.adb_auto_reverse:
            await self.adb.sync_once()

        log.info("Starting The Thing daemon on ws://%s:%d", self.cfg.host, self.cfg.port)
        async with websockets.serve(self.handle_client, self.cfg.host, self.cfg.port):
            await self.poll_loop()

        await self.notifs.stop()

    def stop(self) -> None:
        self._stop_event.set()


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    daemon = TheThingDaemon(root / "config.yaml")

    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)

    for sig in (signal.SIGINT, signal.SIGTERM):
        loop.add_signal_handler(sig, daemon.stop)

    try:
        loop.run_until_complete(daemon.run())
    finally:
        loop.close()


if __name__ == "__main__":
    main()
