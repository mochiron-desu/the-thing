from __future__ import annotations

import argparse
import asyncio
import json
import logging
import signal
import time
from pathlib import Path
from typing import Any, Dict, Optional, Set

import websockets
from websockets.asyncio.server import ServerConnection

from daemon.adb_bridge import AdbBridge
from daemon.background import BackgroundActivityTracker
from daemon.config import ConfigStore
from daemon.events import CapabilityRegistry, EventBus, NormalizedEvent
from daemon.presence import RecognizedPresenceTracker
from daemon.recap import AwayRecapTracker
from daemon.state_engine import LayeredStateResolver
from daemon.telemetry import TelemetrySnapshot
from daemon.watchers.agents import inspect_codex, inspect_freebuff, merge_agent_statuses
from daemon.watchers.antigravity import AntigravityStatus, inspect_antigravity
from daemon.watchers.audio import AudioWatcher
from daemon.watchers.connector import ConnectorWatcher
from daemon.watchers.connectivity import ConnectivityWatcher
from daemon.watchers.dev_hooks import DevHooksWatcher
from daemon.watchers.filesystem import FilesystemWatcher
from daemon.watchers.gnome import GnomeWatcher
from daemon.watchers.hardware import HardwareWatcher
from daemon.watchers.hydration import HydrationScheduler
from daemon.watchers.media import MediaStatus, MediaWatcher
from daemon.watchers.notifications import NotificationWatcher
from daemon.watchers.power import PowerAndSessionWatcher
from daemon.watchers.relay_client import CloudflareRelayClient
from daemon.watchers.system_telemetry import SystemTelemetryCollector
from daemon.watchers.weather import WeatherWatcher
from daemon.watchers.web_trigger import WebTriggerServer

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
log = logging.getLogger("the_thing")


class TheThingDaemon:
    def __init__(self, config_path: Path) -> None:
        self.cfg = ConfigStore(config_path)
        self.cfg.reload_if_changed()

        self.bus = EventBus(maxlen=128)
        self.caps = CapabilityRegistry()
        self.resolver = LayeredStateResolver()
        self.snap = TelemetrySnapshot()

        auto_launch = bool(self.cfg.data["server"].get("adb_auto_launch", True))
        self.adb = AdbBridge(self.cfg.port, auto_launch=auto_launch, bus=self.bus)

        self.sys_tel = SystemTelemetryCollector(self.bus, self.caps.register_collector("system_telemetry"))
        self.power = PowerAndSessionWatcher(self.bus, self.caps.register_collector("power_logind"))
        self.connectivity = ConnectivityWatcher(
            self.bus,
            self.caps.register_collector("connectivity"),
            expose_ssid=bool(self.cfg.data.get("connectivity", {}).get("expose_ssid", True)),
            ping_host=str(self.cfg.data.get("connectivity", {}).get("ping_host", "1.1.1.1")),
            ping_port=int(self.cfg.data.get("connectivity", {}).get("ping_port", 443)),
            ping_interval_sec=float(self.cfg.data.get("connectivity", {}).get("ping_interval_sec", 15.0)),
        )
        self.hardware = HardwareWatcher(
            self.bus,
            self.caps.register_collector("hardware_udev_bluez"),
            on_usb_change=self._trigger_adb_sync,
        )
        self.audio = AudioWatcher(self.bus, self.caps.register_collector("audio_pipewire"))
        self.media = MediaWatcher(self.caps.register_collector("media_mpris"))
        self.notifs = NotificationWatcher(self.bus, self.caps.register_collector("notifications"))
        self.gnome = GnomeWatcher(
            self.bus,
            self.caps.register_collector("gnome_wayland"),
            idle_timeout_ms=int(self.cfg.data.get("gnome", {}).get("idle_timeout_ms", 120000)),
        )
        life_cfg = self.cfg.data.get("life", {})
        self.dev_hooks = DevHooksWatcher(
            self.bus,
            self.caps.register_collector("developer_hooks"),
            watched_repos=self.cfg.watched_repos,
            git_reconcile_sec=float(self.cfg.data.get("developer", {}).get("git_reconcile_sec", 15.0)),
            session_idle_reset_min=float(life_cfg.get("session_idle_reset_min", 2.0)),
            activity_days=int(life_cfg.get("activity_days", 35)),
        )
        self.fs_watcher = FilesystemWatcher(
            self.bus,
            watch_dirs=self.cfg.fs_watch_dirs,
            health=self.caps.register_collector("filesystem"),
            poll_sec=float(self.cfg.data.get("filesystem", {}).get("poll_sec", 2.5)),
        )
        self.agy_health = self.caps.register_collector("antigravity")
        self.codex_health = self.caps.register_collector("codex")
        self.freebuff_health = self.caps.register_collector("freebuff")
        self.weather = WeatherWatcher()
        self.background = BackgroundActivityTracker()
        hyd_cfg = self.cfg.data.get("hydration", {})
        self.hydration = HydrationScheduler(
            self.bus,
            schedule=hyd_cfg.get("schedule"),
            reminder_ttl_sec=float(hyd_cfg.get("reminder_ttl_sec", 90.0)),
            state_path=Path(str(hyd_cfg.get("state_path", "~/.local/state/the-thing/hydration.json"))),
        )
        recap_cfg = self.cfg.data.get("recap", {})
        self.recap = AwayRecapTracker(
            self.bus,
            ttl_sec=float(recap_cfg.get("ttl_sec", 14.0)),
        )
        wt_cfg = self.cfg.data.get("web_trigger", {})
        self.web_trigger = WebTriggerServer(
            self.bus,
            self.caps.register_collector("web_trigger"),
            host=str(wt_cfg.get("host", "127.0.0.1")),
            port=int(wt_cfg.get("port", 27191)),
            allowed_origins=[str(o) for o in wt_cfg.get("allowed_origins", [])],
            default_ttl_sec=float(wt_cfg.get("default_ttl_sec", 0.0)),
            per_ip_limit=int(wt_cfg.get("per_ip_limit", 2)),
            per_ip_window_sec=float(wt_cfg.get("per_ip_window_sec", 30.0)),
            global_cooldown_sec=float(wt_cfg.get("global_cooldown_sec", 6.0)),
            shared_secret=str(wt_cfg.get("shared_secret", "")) or None,
        )
        relay_cfg = self.cfg.data.get("cloudflare_relay", {})
        self.relay_client = CloudflareRelayClient(
            self.caps.register_collector("cloudflare_relay"),
            relay_url=str(relay_cfg.get("url", "")),
            relay_token=str(relay_cfg.get("token", "")),
            local_alert_url=f"http://{wt_cfg.get('host', '127.0.0.1')}:{int(wt_cfg.get('port', 27191))}/api/v1/alert",
        )
        conn_cfg = self.cfg.data.get("connector", {})
        self.connector = ConnectorWatcher(
            self.bus,
            self.caps.register_collector("telegram_connector"),
            url=str(conn_cfg.get("url", "http://127.0.0.1:8765/api/peer/nodes")),
            secret_path=Path(str(conn_cfg.get("secret_path", "/home/surajwork/Coding/misc/telegram-antigravity-connector/.peer_secret"))),
            poll_sec=float(conn_cfg.get("poll_sec", 10.0)),
        )

        self.clients: Set[ServerConnection] = set()
        self._mobile_face_until = 0.0
        self._mobile_face_last_ts = 0.0
        self._mobile_face_hits = 0
        presence_cfg = self.cfg.data.get("presence", {})
        self.presence = RecognizedPresenceTracker(
            path=Path(str(presence_cfg.get("state_path", "~/.local/state/the-thing/recognized-presence.jsonl"))),
            away_after_sec=float(presence_cfg.get("away_after_sec", 90.0)),
            unknown_after_sec=float(presence_cfg.get("unknown_after_sec", 35.0)),
            session_gap_sec=float(presence_cfg.get("session_gap_sec", 900.0)),
            retention_days=int(presence_cfg.get("retention_days", 90)),
        )
        self.last_payload_json: str = ""
        self._last_sent_fingerprint: str = ""
        self._last_sent_ts: float = 0.0
        self._last_battery_ts: float = 0.0
        self._sim_override: Optional[str] = None
        self._sim_until: float = 0.0
        self._stop_event = asyncio.Event()

    def _trigger_adb_sync(self) -> None:
        if self.cfg.adb_auto_reverse:
            asyncio.create_task(self.adb.sync_once())

    def _sync_config_to_watchers(self) -> None:
        ncfg = self.cfg.data.get("notifications", {})
        self.notifs.priority_apps = [s.lower() for s in ncfg.get("priority_apps", [])]
        self.notifs.teams_keywords = [s.lower() for s in ncfg.get("teams_keywords", [])]
        self.notifs.include_body = bool(ncfg.get("include_body", True))
        self.connectivity.expose_ssid = bool(self.cfg.data.get("connectivity", {}).get("expose_ssid", True))
        self.fs_watcher.watch_dirs = self.cfg.fs_watch_dirs
        self.dev_hooks.watched_repos = self.cfg.watched_repos
        hyd_cfg = self.cfg.data.get("hydration", {})
        if hyd_cfg.get("schedule"):
            self.hydration.schedule = [str(s) for s in hyd_cfg["schedule"]]
        self.hydration.reminder_ttl_sec = float(hyd_cfg.get("reminder_ttl_sec", 90.0))
        recap_cfg = self.cfg.data.get("recap", {})
        self.recap.ttl_sec = float(recap_cfg.get("ttl_sec", 14.0))
        presence_cfg = self.cfg.data.get("presence", {})
        self.presence.away_after_sec = max(15.0, float(presence_cfg.get("away_after_sec", 90.0)))
        self.presence.unknown_after_sec = max(15.0, float(presence_cfg.get("unknown_after_sec", 35.0)))
        self.presence.session_gap_sec = max(0.0, float(presence_cfg.get("session_gap_sec", 900.0)))
        self.presence.retention_days = max(7, int(presence_cfg.get("retention_days", 90)))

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
            await self.media.control(str(msg.get("action", "")))
        elif cmd == "dismiss_notif":
            self.notifs.dismiss()
        elif cmd == "dismiss_water":
            self.hydration.dismiss(drank=True)
        elif cmd == "log_water":
            self.hydration.log_sip()
        elif cmd == "trigger_water":
            self.hydration.trigger_now()
        elif cmd == "dismiss_recap":
            self.recap.dismiss()
        elif cmd == "clear_presence_history":
            self.presence.clear_history()
            log.info("Recognized presence history cleared from phone request")
        elif cmd == "dismiss_led_alert":
            delivery_id = self.web_trigger.dismiss_alert()
            if delivery_id:
                await self.relay_client.send_dismiss(delivery_id)
        elif cmd == "face_presence" and msg.get("present") is True:
            # Presence only extends while the laptop session is unlocked.
            if (
                not self.snap.screen_locked
                and not self.snap.system_suspending
                and self.presence.state != "paused"
            ):
                now = time.time()
                was_active = now < self._mobile_face_until
                self._mobile_face_until = now + 8.0
                self._mobile_face_last_ts = now
                self._mobile_face_hits += 1
                previous_presence = self.presence.state
                self.presence.recognized(now)
                self.recap.dismiss()
                if not was_active:
                    log.info("Face presence lease started (hits=%d)", self._mobile_face_hits)
                if previous_presence != "present":
                    log.info("Recognized presence state: present")
        elif cmd == "presence_tracking":
            camera_state = str(msg.get("state", "unknown")).strip().lower()
            if camera_state in ("active", "paused", "unavailable"):
                previous_presence = self.presence.state
                self.presence.tracking_status(camera_state)
                if previous_presence != self.presence.state:
                    log.info("Recognized presence state: %s (%s)", self.presence.state, self.presence.reason)
        elif cmd == "diagnostics":
            now = time.time()
            await ws.send(
                json.dumps(
                    {
                        "type": "diagnostics",
                        "diagnostics": self.caps.diagnostics(),
                        "recent_events": self.bus.recent(15),
                        "face_presence": {
                            "active": (
                                not self.snap.screen_locked
                                and not self.snap.system_suspending
                                and now < self._mobile_face_until
                            ),
                            "screen_locked": bool(self.snap.screen_locked),
                            "lease_remaining_sec": round(max(0.0, self._mobile_face_until - now), 2),
                            "last_seen_ts": round(self._mobile_face_last_ts, 3) if self._mobile_face_last_ts else None,
                            "hits": self._mobile_face_hits,
                        },
                        "recognized_presence": self.presence.snapshot(now),
                    }
                )
            )
        elif cmd == "simulate":
            state = msg.get("state")
            ttl = float(msg.get("ttl_sec", 8.0))
            self._sim_override = str(state) if state else None
            self._sim_until = time.time() + ttl
        elif cmd == "simulate_event":
            ev_type = str(msg.get("event", "build.succeeded"))
            self.bus.emit(NormalizedEvent(ev_type, "simulator", msg.get("data") or {}, priority=90, ttl_sec=5.0))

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

    def _payload_fingerprint(self, p: Dict[str, Any]) -> str:
        # Exclude volatile timestamp & sub-1% float noise to prevent redundant broadcasts
        conn = dict(p["connector"])
        conn.pop("checked_ts", None)
        conn["nodes"] = [
            {k: v for k, v in n.items() if k != "last_heartbeat_ts"}
            for n in conn.get("nodes", [])
        ]
        slim = {
            "primary": p["primary_state"],
            "mood": p["mood_text"],
            "char": p["character"],
            "agy": p["antigravity"],
            "media": p["media"],
            "notif": p["notification"],
            "notif_hist": p.get("notification_history", []),
            "sys": {
                "cpu": int(round(p["system"]["cpu_percent"])),
                "ram": int(round(p["system"]["ram_percent"])),
                "batt": p["system"]["battery_percent"],
                "plug": p["system"]["battery_plugged"],
                "mic": p["system"]["mic_active"],
                "lock": p["system"]["screen_locked"],
            },
            "layers": p["layers"],
            "weather": p["weather"],
            "bg": p["background"],
            "conn": conn,
            "hyd": p["hydration"],
            "recap": p["recap"],
            "presence": p.get("presence", {}),
            "led": p["led_board"],
            "senses": {
                "wind_bucket": (
                    int(p["senses"]["wind_speed_kmh"] // 5) * 5
                    if p.get("senses", {}).get("wind_speed_kmh") is not None
                    else None
                ),
                "wind_dir": p.get("senses", {}).get("wind_dir_deg"),
                "weather_code": p.get("senses", {}).get("weather_code"),
                "is_day": p.get("senses", {}).get("is_day"),
                "sunrise": p.get("senses", {}).get("sunrise"),
                "sunset": p.get("senses", {}).get("sunset"),
                "session_min": int(round(p.get("senses", {}).get("session_minutes", 0.0))),
                "fail_streak": p.get("senses", {}).get("build_fail_streak", 0),
                "commits_today": p.get("senses", {}).get("commits_today", 0),
                "activity_35d": p.get("senses", {}).get("activity_35d", []),
                "agent_phase": p.get("senses", {}).get("agent_phase", "idle"),
            },
            "temp": int(round(p["telemetry"]["cpu_temp_c"])) if p["telemetry"]["cpu_temp_c"] is not None else None,
        }
        return json.dumps(slim, sort_keys=True, separators=(",", ":"))

    async def poll_loop(self) -> None:
        adb_tick = 0
        while not self._stop_event.is_set():
            if self.cfg.reload_if_changed():
                log.info("Reloaded config.yaml")
                self._sync_config_to_watchers()

            # Reconcile ADB every 12 ticks, or every 3 ticks while no phone is connected
            adb_interval = 12 if self.clients else 3
            if self.cfg.adb_auto_reverse and adb_tick % adb_interval == 0:
                await self.adb.sync_once()
            adb_tick += 1

            sys_cfg = self.cfg.data.get("system", {})
            if sys_cfg.get("enabled", True):
                self.sys_tel.sample(
                    self.snap,
                    psi_interval=float(sys_cfg.get("psi_interval_sec", 2.0)),
                    thermal_interval=float(sys_cfg.get("thermal_interval_sec", 3.0)),
                )

            now = time.time()
            batt_interval = float(sys_cfg.get("battery_interval_sec", 15.0))
            if (now - self._last_battery_ts) >= batt_interval:
                self._last_battery_ts = now
                self.power.poll_sysfs(self.snap)

            self.power.apply_to(self.snap)
            self.connectivity.apply_to(self.snap)
            self.hardware.apply_to(self.snap)
            self.audio.apply_to(self.snap)
            self.gnome.apply_to(self.snap)
            if sys_cfg.get("detect_screen_lock", True):
                self.snap.screen_locked = bool(self.gnome.screen_locked or self.power.session_locked)
            else:
                self.snap.screen_locked = False
            if self.snap.screen_locked or self.snap.system_suspending:
                self._mobile_face_until = 0.0
            self.dev_hooks.apply_to(self.snap)
            self.snap.face_present = bool(
                not self.snap.screen_locked and not self.snap.system_suspending and now < self._mobile_face_until
            )
            recognized_presence = self.presence.poll(now)
            if self.snap.face_present:
                self.snap.user_idle = False

            agy_cfg = self.cfg.data.get("antigravity", {})
            if agy_cfg.get("enabled", True):
                agy = inspect_antigravity(
                    watch_dirs=self.cfg.antigravity_dirs,
                    active_window_sec=float(agy_cfg.get("active_window_sec", 8.0)),
                    approval_stall_sec=float(agy_cfg.get("approval_stall_sec", 6.0)),
                    bus=self.bus,
                    health=self.agy_health,
                )
            else:
                agy = AntigravityStatus()

            agents_cfg = self.cfg.data.get("agents", {})
            codex_cfg = agents_cfg.get("codex", {})
            if codex_cfg.get("enabled", True):
                codex_status = inspect_codex(
                    sessions_dir=self.cfg.codex_sessions_dir,
                    active_window_sec=float(codex_cfg.get("active_window_sec", 8.0)),
                    approval_stall_sec=float(codex_cfg.get("approval_stall_sec", 6.0)),
                    bus=self.bus,
                    health=self.codex_health,
                    now=now,
                )
            else:
                codex_status = AntigravityStatus(source="codex")

            freebuff_cfg = agents_cfg.get("freebuff", {})
            if freebuff_cfg.get("enabled", True):
                freebuff_status = inspect_freebuff(
                    desktop_dir=self.cfg.freebuff_desktop_dir,
                    active_window_sec=float(freebuff_cfg.get("active_window_sec", 8.0)),
                    approval_stall_sec=float(freebuff_cfg.get("approval_stall_sec", 6.0)),
                    bus=self.bus,
                    health=self.freebuff_health,
                    now=now,
                )
            else:
                freebuff_status = AntigravityStatus(source="freebuff")

            agy = merge_agent_statuses([agy, codex_status, freebuff_status])

            media_cfg = self.cfg.data.get("media", {})
            if media_cfg.get("enabled", True):
                media = await self.media.poll(
                    detect_raw_audio=bool(media_cfg.get("detect_raw_audio", True)),
                    raw_audio_active=self.audio.has_raw_playback,
                )
            else:
                media = MediaStatus()

            notif_ttl = float(self.cfg.data.get("notifications", {}).get("bubble_ttl_sec", 10.0))
            notif = self.notifs.get_active(ttl_sec=notif_ttl)
            weather = await self.weather.get()
            user_active = (
                not self.snap.screen_locked
                and not self.snap.user_idle
                and not self.snap.system_suspending
            ) or agy.state == "working"
            self.dev_hooks.note_activity(user_active, now=now)
            self.dev_hooks.apply_to(self.snap, now=now)
            background = self.background.update(self.snap, self.fs_watcher.partial_downloads())
            hyd_enabled = bool(self.cfg.data.get("hydration", {}).get("enabled", True))
            water = self.hydration.poll(self.snap, enabled=hyd_enabled)
            hydration_status = self.hydration.status(enabled=hyd_enabled)
            conn_enabled = bool(self.cfg.data.get("connector", {}).get("enabled", True))
            recap_enabled = bool(self.cfg.data.get("recap", {}).get("enabled", True))
            recap = (
                self.recap.poll(
                    user_idle=self.snap.user_idle,
                    screen_locked=self.snap.screen_locked,
                    system_suspending=self.snap.system_suspending,
                    now=now,
                )
                if recap_enabled
                else {"active": False, "id": None, "away_sec": 0, "summary": None, "items": []}
            )

            conn_snap = self.connector.snapshot(enabled=conn_enabled)
            led_board = self.web_trigger.led_board_state(self.snap, agy, media, connector=conn_snap, now=now)

            if self.snap.screen_locked or self.snap.system_suspending:
                presence = "locked"
            elif self.snap.mic_active:
                presence = "in_call"
            elif self.snap.user_idle and agy.state != "working":
                presence = "away"
            else:
                presence = "at_desk"
            if presence == "locked":
                activity = "Laptop locked"
            elif presence == "in_call":
                activity = "In a call"
            elif presence == "away":
                activity = "Away"
            elif agy.state == "approval_needed":
                activity = "Waiting for approval"
            elif agy.state == "working":
                activity = "Coding" if agy.phase in ("coding", "editing") else "Working"
            else:
                activity = "At desk"
            await self.relay_client.send_status(presence, activity)

            payload = self.resolver.build_payload(
                self.cfg,
                agy,
                media,
                notif,
                self.snap,
                self.bus,
                weather,
                adb_devices=len(self.adb.connected_devices),
                background=background,
                connector=conn_snap,
                water=water,
                hydration_status=hydration_status,
                recap=recap,
                notif_history=self.notifs.recent_history(),
                led_board=led_board,
                presence=recognized_presence,
            )

            if self._sim_override and time.time() < self._sim_until:
                payload["primary_state"] = self._sim_override
                payload["mood_text"] = f"Simulated: {self._sim_override}"

            fp = self._payload_fingerprint(payload)
            encoded = json.dumps(payload, separators=(",", ":"))
            self.last_payload_json = encoded

            if fp != self._last_sent_fingerprint or (now - self._last_sent_ts) >= self.cfg.heartbeat_sec:
                self._last_sent_fingerprint = fp
                self._last_sent_ts = now
                await self.broadcast(encoded)

            try:
                await asyncio.wait_for(self._stop_event.wait(), timeout=self.cfg.poll_interval)
            except asyncio.TimeoutError:
                pass

    async def run(self) -> None:
        self._sync_config_to_watchers()
        caps = await self.caps.probe()
        log.info("Host capabilities: %s", {k: v for k, v in caps.items() if v})

        if self.cfg.data.get("notifications", {}).get("enabled", True):
            self.notifs.start()
        if self.cfg.data.get("system", {}).get("enabled", True):
            self.power.start()
        if self.cfg.data.get("connectivity", {}).get("enabled", True):
            self.connectivity.start()
        if self.cfg.data.get("hardware", {}).get("enabled", True):
            self.hardware.start()
        if self.cfg.data.get("media", {}).get("enabled", True):
            self.audio.start()
        if self.cfg.data.get("gnome", {}).get("enabled", True):
            self.gnome.start()
        if self.cfg.data.get("developer", {}).get("enabled", True):
            self.dev_hooks.start()
        if self.cfg.data.get("filesystem", {}).get("enabled", True):
            self.fs_watcher.start()
        if self.cfg.data.get("connector", {}).get("enabled", True):
            self.connector.start()
        if self.cfg.data.get("web_trigger", {}).get("enabled", True):
            self.web_trigger.start()
        if self.cfg.data.get("cloudflare_relay", {}).get("enabled", True):
            self.relay_client.start()

        if self.cfg.adb_auto_reverse:
            await self.adb.sync_once()

        log.info("Starting The Thing daemon v2 on ws://%s:%d", self.cfg.host, self.cfg.port)
        async with websockets.serve(self.handle_client, self.cfg.host, self.cfg.port):
            await self.poll_loop()

        await asyncio.gather(
            self.notifs.stop(),
            self.power.stop(),
            self.connectivity.stop(),
            self.hardware.stop(),
            self.audio.stop(),
            self.gnome.stop(),
            self.dev_hooks.stop(),
            self.fs_watcher.stop(),
            self.connector.stop(),
            self.web_trigger.stop(),
            self.relay_client.stop(),
            return_exceptions=True,
        )

    def stop(self) -> None:
        self._stop_event.set()


async def _print_diagnostics(host: str, port: int) -> None:
    uri = f"ws://{host}:{port}"
    async with websockets.connect(uri, open_timeout=3.0) as ws:
        await ws.send(json.dumps({"cmd": "diagnostics"}))
        for _ in range(5):
            raw = await asyncio.wait_for(ws.recv(), timeout=3.0)
            msg = json.loads(raw)
            if msg.get("type") == "diagnostics":
                print(json.dumps(msg, indent=2))
                return


def main() -> None:
    parser = argparse.ArgumentParser(description="The Thing Desktop Companion Daemon")
    parser.add_argument("--diagnostics", action="store_true", help="Query running daemon diagnostics and exit")
    args = parser.parse_args()

    root = Path(__file__).resolve().parent.parent
    cfg = ConfigStore(root / "config.yaml")
    cfg.reload_if_changed()

    if args.diagnostics:
        asyncio.run(_print_diagnostics(cfg.host, cfg.port))
        return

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
