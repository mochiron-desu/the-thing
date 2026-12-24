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
from daemon.rules import RuleEngine
from daemon.state_engine import LayeredStateResolver
from daemon.telemetry import TelemetrySnapshot
from daemon.watchers.agents import inspect_codex, inspect_freebuff, merge_agent_statuses
from daemon.watchers.antigravity import AntigravityStatus, inspect_antigravity, map_agent_phase
from daemon.watchers.approvals import ApprovalHookServer, ApprovalStore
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
from daemon.watchers.quota import QuotaWatcher
from daemon.watchers.relay_client import CloudflareRelayClient
from daemon.watchers.system_telemetry import SystemTelemetryCollector
from daemon.watchers.weather import WeatherWatcher
from daemon.watchers.web_trigger import WebTriggerServer
from daemon.watchers.wifi_link import WifiLinkServer, local_hosts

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

        self.clients: Set[ServerConnection] = set()
        srv_cfg = self.cfg.data["server"]
        auto_launch = bool(srv_cfg.get("adb_auto_launch", True))
        self.adb = AdbBridge(
            self.cfg.port,
            auto_launch=auto_launch,
            bus=self.bus,
            trust_path=Path(str(srv_cfg.get("adb_trust_path", "~/.config/the-thing/trusted_usb.json"))),
            require_trust=bool(srv_cfg.get("adb_require_trust", True)),
            auto_trust_initial=bool(srv_cfg.get("adb_auto_trust_initial", True)),
        )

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
        quota_cfg = self.cfg.data.get("quota", {})
        self.quota = QuotaWatcher(
            binary=str(quota_cfg.get("binary", "") or ""),
            interval_sec=float(quota_cfg.get("interval_sec", 120.0)),
            snapshot_interval_sec=float(quota_cfg.get("snapshot_interval_sec", 300.0)),
            history_path=str(quota_cfg.get("history_path", "~/.local/state/the-thing/quota-history.json")),
            history_days=float(quota_cfg.get("history_days", 8)),
        )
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

        appr_cfg = self.cfg.data.get("approvals", {})
        self.approvals = ApprovalStore(
            timeout_sec=float(appr_cfg.get("timeout_sec", 120.0)),
            max_pending=int(appr_cfg.get("max_pending", 8)),
            enabled=bool(appr_cfg.get("enabled", True)),
            has_phone=lambda: bool(self.clients),
        )
        self.approval_health = self.caps.register_collector("approvals", enabled=bool(appr_cfg.get("enabled", True)))
        self.approvals_server = ApprovalHookServer(
            self.approvals,
            host=str(appr_cfg.get("host", "127.0.0.1")),
            port=int(appr_cfg.get("port", 27192)),
            health=self.approval_health,
        )
        wifi_cfg = self.cfg.data.get("wifi_link", {})
        self.wifi_link = WifiLinkServer(
            host=str(wifi_cfg.get("host", "0.0.0.0")),
            port=int(wifi_cfg.get("port", 27193)),
            code_ttl_sec=float(wifi_cfg.get("code_ttl_sec", 300.0)),
            state_path=Path(str(wifi_cfg.get("state_path", "~/.config/the-thing/wifi-link.json"))),
            tls_dir=Path(str(wifi_cfg.get("tls_dir", "~/.config/the-thing/tls"))),
            health=self.caps.register_collector("wifi_link", enabled=bool(wifi_cfg.get("enabled", True))),
        )
        self._wifi_enabled = bool(wifi_cfg.get("enabled", True))
        self._wifi_ws = None
        self.rules_engine = RuleEngine(self.cfg.data.get("rules", []))
        self._last_rules_cfg: Any = None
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
        rules_cfg = self.cfg.data.get("rules", [])
        if rules_cfg != self._last_rules_cfg:
            self.rules_engine.set_rules(rules_cfg)
            self._last_rules_cfg = rules_cfg

    async def handle_client(self, ws: ServerConnection) -> None:
        await self._serve_client(ws)

    async def handle_wifi_client(self, ws: ServerConnection) -> None:
        """TLS WebSocket connection: first message must pair with a code or authenticate with a token."""
        try:
            raw = await asyncio.wait_for(ws.recv(), timeout=10.0)
            msg = json.loads(raw)
        except Exception:
            return
        cmd = msg.get("cmd") if isinstance(msg, dict) else None
        if cmd == "pair":
            token = self.wifi_link.claim_code(str(msg.get("code") or ""))
            if not token:
                await ws.send(json.dumps({"type": "error", "error": "pair_failed"}))
                await ws.close(4003, "pair failed")
                return
            await ws.send(
                json.dumps(
                    {
                        "type": "paired",
                        "token": token,
                        "port": self.wifi_link.port,
                        "fingerprint": self.wifi_link.fingerprint,
                    }
                )
            )
            log.info("Phone paired over Wi-Fi link")
        elif cmd == "auth":
            if not self.wifi_link.verify_token(str(msg.get("token") or "")):
                await ws.send(json.dumps({"type": "error", "error": "unauthorized"}))
                await ws.close(4003, "unauthorized")
                return
        else:
            await ws.close(4003, "auth required")
            return
        await self._serve_client(ws)

    async def _serve_client(self, ws: ServerConnection) -> None:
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
        elif cmd == "approval_decision":
            ok = self.approvals.decide(str(msg.get("id") or ""), str(msg.get("decision") or "").strip().lower())
            await ws.send(json.dumps({"type": "approval_ack", "id": msg.get("id"), "ok": ok}))
        elif cmd == "pairing_code":
            # Only the local machine or the ADB tunnel (loopback) may mint a pairing code.
            peer = getattr(ws, "remote_address", None)
            peer_ip = str(peer[0]) if isinstance(peer, tuple) and peer else ""
            if not self._wifi_enabled:
                await ws.send(json.dumps({"type": "error", "error": "wifi_link_disabled"}))
            elif peer_ip not in ("127.0.0.1", "::1"):
                await ws.send(json.dumps({"type": "error", "error": "local_only"}))
            else:
                info = self.wifi_link.create_pairing()
                await ws.send(json.dumps({"type": "pairing", **info}))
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
                        "approvals": self.approvals.snapshot(now),
                        "wifi_link": {
                            "enabled": self._wifi_enabled,
                            "port": self.wifi_link.port,
                            "fingerprint": self.wifi_link.fingerprint,
                            "paired_count": self.wifi_link.paired_count(),
                            "hosts": local_hosts(),
                        },
                        "adb_trust": {
                            "require_trust": self.adb.require_trust,
                            "pending": list(self.adb.pending_trust),
                            "trusted": sorted(self.adb.trusted_serials),
                            "ignored": sorted(self.adb.ignored_serials),
                        },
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
            "approvals": p.get("approvals", {}),
            "toast": p.get("toast"),
            "rules": p.get("rules", {}),
            "quota": {
                "groups": p.get("quota", {}).get("groups"),
                "lowest": p.get("quota", {}).get("lowest"),
                "available": p.get("quota", {}).get("available"),
                "history": p.get("quota", {}).get("history", [])[-1:],
            },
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
            quota_cfg = self.cfg.data.get("quota", {})
            quota_snapshot = self.quota.observe(
                enabled=bool(quota_cfg.get("enabled", True)), now=now
            )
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

            # Config-driven rules evaluated before the payload is built.
            rules_cfg = self.cfg.data.get("rules", [])
            if rules_cfg != self._last_rules_cfg:
                self.rules_engine.set_rules(rules_cfg)
                self._last_rules_cfg = rules_cfg
            approval_pending = self.approvals.pending_count() if self.approvals else 0
            high_cpu = float(self.cfg.data.get("system", {}).get("high_cpu_threshold", 80.0))
            high_temp = float(self.cfg.data.get("system", {}).get("high_temp_threshold", 80.0))
            if self.snap.screen_locked or self.snap.system_suspending:
                rule_primary = "sleeping"
            elif self.snap.mic_active:
                rule_primary = "on_call"
            elif approval_pending > 0 or agy.state == "approval_needed":
                rule_primary = "approval_needed"
            elif water is not None:
                rule_primary = "water_reminder"
            elif agy.state == "working":
                rule_primary = "working"
            elif media.playing:
                rule_primary = "media"
            elif self.snap.cpu_percent >= high_cpu or (self.snap.cpu_temp_c is not None and self.snap.cpu_temp_c >= high_temp):
                rule_primary = "overheated"
            else:
                rule_primary = "idle"
            rule_ctx = {
                "primary_state": rule_primary,
                "base": rule_primary,
                "agent_state": agy.state,
                "agent_source": agy.source,
                "agent_phase": map_agent_phase(agy),
                "screen_locked": bool(self.snap.screen_locked or self.snap.system_suspending),
                "mic_active": bool(self.snap.mic_active),
                "media_playing": bool(media.playing),
                "water_active": water is not None,
                "build_status": self.snap.build_status,
                "test_status": self.snap.test_status,
                "cpu_percent": self.snap.cpu_percent,
                "cpu_temp": self.snap.cpu_temp_c,
                "battery": self.snap.battery_percent,
            }
            rules_active, rule_fired = self.rules_engine.update(rule_ctx, now=now)
            for act in rule_fired:
                kind = act.get("action")
                if kind == "notify":
                    self.web_trigger.queue_toast(
                        app=str(act.get("app") or "The Thing"),
                        title=str(act.get("title") or act.get("text") or act.get("rule") or "Rule"),
                        text=str(act.get("text") or ""),
                        seconds=float(act.get("seconds", 6.0) or 6.0),
                        wake=bool(act.get("wake", True)),
                        now=now,
                    )
                elif kind == "buzz":
                    ttl_val = act.get("ttl_sec")
                    self.web_trigger.trigger_alert(
                        message=str(act.get("text") or "ALERT!"),
                        ttl_sec=float(ttl_val) if ttl_val is not None else 10.0,
                        buzzer=bool(act.get("buzzer", True)),
                        now=now,
                    )
                elif kind == "reaction":
                    self.bus.emit(
                        NormalizedEvent(
                            str(act.get("event") or "rule.fired"),
                            "rules",
                            {"rule": act.get("rule")},
                            priority=int(act.get("priority", 60) or 60),
                            ttl_sec=float(act.get("ttl_sec", 5.0) or 5.0),
                        )
                    )
            rule_led_text = self.rules_engine.led_text(rules_active)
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
            led_board = self.web_trigger.led_board_state(
                self.snap, agy, media, connector=conn_snap, now=now, info_override=rule_led_text
            )
            approvals_snapshot = self.approvals.snapshot(now) if self.approvals else []
            toast_snapshot = self.web_trigger.toast_state(
                now=now, redact=bool(self.snap.screen_locked or self.snap.system_suspending)
            )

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
            elif agy.state == "approval_needed" or approvals_snapshot:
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
                approvals=approvals_snapshot,
                toast=toast_snapshot,
                rules_active=rules_active,
                quota=quota_snapshot,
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
        if self.approvals.enabled:
            self.approvals_server.start()
        if self.cfg.data.get("cloudflare_relay", {}).get("enabled", True):
            self.relay_client.start()

        if self.cfg.adb_auto_reverse:
            await self.adb.sync_once()

        tls_ctx = None
        if self._wifi_enabled:
            try:
                tls_ctx = self.wifi_link.ssl_context()
            except Exception as exc:
                log.warning("Wi-Fi link disabled: %s", exc)
                tls_ctx = None

        log.info("Starting The Thing daemon v2 on ws://%s:%d", self.cfg.host, self.cfg.port)
        async with websockets.serve(self.handle_client, self.cfg.host, self.cfg.port):
            if tls_ctx is not None:
                try:
                    self._wifi_ws = await websockets.serve(
                        self.handle_wifi_client, self.wifi_link.host, self.wifi_link.port, ssl=tls_ctx
                    )
                    log.info("Wi-Fi link active on wss://%s:%d (fp %s)", self.wifi_link.host, self.wifi_link.port, self.wifi_link.fingerprint[:16])
                except Exception as exc:
                    log.warning("Wi-Fi link failed to start: %s", exc)
                    self._wifi_ws = None
            await self.poll_loop()

        if self._wifi_ws is not None:
            self._wifi_ws.close()
            await self._wifi_ws.wait_closed()

        await asyncio.gather(
            self.approvals_server.stop(),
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
