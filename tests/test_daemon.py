from __future__ import annotations

import asyncio
import time
import unittest
from pathlib import Path

from daemon.adb_bridge import AdbBridge
from daemon.background import BackgroundActivityTracker
from daemon.recap import AwayRecapTracker
from daemon.watchers.connector import ConnectorWatcher
from daemon.watchers.hydration import HydrationScheduler
from daemon.watchers.web_trigger import WebTriggerServer
from daemon.config import ConfigStore
from daemon.events import CapabilityRegistry, EventBus, NormalizedEvent
from daemon.state_engine import LayeredStateResolver
from daemon.telemetry import DerivedStateTracker, TelemetrySnapshot
from daemon.watchers.antigravity import AntigravityStatus
from daemon.watchers.media import MediaStatus
from daemon.watchers.notifications import NotificationEvent
from daemon.watchers.system_telemetry import SystemTelemetryCollector
from daemon.watchers.weather import WeatherStatus


class TestEventBusAndDerived(unittest.TestCase):
    def test_weather_payload_includes_additive_wind_fields(self) -> None:
        payload = LayeredStateResolver().build_payload(
            cfg=ConfigStore(Path("/nonexistent/config.yaml")),
            agy=AntigravityStatus(), media=MediaStatus(), notif=None,
            snap=TelemetrySnapshot(), bus=EventBus(),
            weather=WeatherStatus(
                condition="cloudy", wind_speed_kmh=18.5, wind_dir_deg=270, weather_code=3,
            ),
        )
        self.assertEqual(payload["weather"]["wind_speed_kmh"], 18.5)
        self.assertEqual(payload["weather"]["wind_dir_deg"], 270)
        self.assertEqual(payload["weather"]["weather_code"], 3)

    def test_event_bus_bounded_and_priority(self) -> None:
        bus = EventBus(maxlen=4)
        for i in range(6):
            bus.emit(NormalizedEvent(f"ev.{i}", "test", priority=10 + i, ttl_sec=5.0))
        self.assertEqual(len(bus.events), 4)
        active = bus.active_reaction()
        self.assertIsNotNone(active)
        self.assertEqual(active.type, "ev.5")

    def test_event_dedup_and_expiry(self) -> None:
        bus = EventBus()
        ok1 = bus.emit(NormalizedEvent("usb.add", "udev", correlation_id="1", ttl_sec=0.01), dedup_window_sec=2.0)
        ok2 = bus.emit(NormalizedEvent("usb.add", "udev", correlation_id="1", ttl_sec=0.01), dedup_window_sec=2.0)
        self.assertTrue(ok1)
        self.assertFalse(ok2)
        time.sleep(0.02)
        self.assertIsNone(bus.active_reaction())

    def test_hysteresis_prevents_flicker(self) -> None:
        tr = DerivedStateTracker()
        snap = TelemetrySnapshot(cpu_percent=82.0, cpu_temp_c=83.0)
        d1 = tr.update(snap, high_cpu_thresh=80.0, high_temp_thresh=80.0)
        self.assertTrue(d1["cpu_high"])
        self.assertTrue(d1["thermal_warning"])

        # Slight dip below 80 should NOT clear immediately
        snap.cpu_percent = 75.0
        snap.cpu_temp_c = 77.0
        d2 = tr.update(snap, high_cpu_thresh=80.0, high_temp_thresh=80.0)
        self.assertTrue(d2["cpu_high"])
        self.assertTrue(d2["thermal_warning"])

        # Clear below hysteresis low threshold
        snap.cpu_percent = 60.0
        snap.cpu_temp_c = 70.0
        d3 = tr.update(snap, high_cpu_thresh=80.0, high_temp_thresh=80.0)
        self.assertFalse(d3["cpu_high"])
        self.assertFalse(d3["thermal_warning"])


class TestLayeredResolver(unittest.TestCase):
    def test_coexisting_layers(self) -> None:
        cfg = ConfigStore(Path("/nonexistent/config.yaml"))
        bus = EventBus()
        bus.emit(NormalizedEvent("build.succeeded", "build", {"tool": "gradle"}, priority=70, ttl_sec=5.0))
        resolver = LayeredStateResolver()
        snap = TelemetrySnapshot(cpu_percent=85.0, cpu_temp_c=84.0, wifi_connected=True, internet_ok=True, git_dirty=True)
        payload = resolver.build_payload(
            cfg=cfg,
            agy=AntigravityStatus(state="working", active_sessions=1, current_tool="edit_file", detail="Editing"),
            media=MediaStatus(playing=True, player="chromium", title="Lo-Fi", artist="Artist"),
            notif=NotificationEvent(app="Teams", summary="Ping", body="Hi", is_teams=True, timestamp=time.time()),
            snap=snap,
            bus=bus,
            adb_devices=1,
        )
        self.assertEqual(payload["schema"], "2.0")
        self.assertEqual(payload["layers"]["base"], "coding")
        self.assertEqual(payload["layers"]["accessory_override"], "headphones")
        self.assertEqual(payload["layers"]["overlay"], "sweat")
        self.assertTrue(payload["layers"]["environment"]["confetti"])
        self.assertTrue(payload["layers"]["environment"]["heat_shimmer"])
        self.assertGreaterEqual(payload["layers"]["objects"]["desk_clutter"], 1)


class TestHostCollectors(unittest.TestCase):
    def test_direct_procfs_sysfs(self) -> None:
        bus = EventBus()
        col = SystemTelemetryCollector(bus)
        snap = TelemetrySnapshot()
        col.sample(snap, psi_interval=0.0, thermal_interval=0.0)
        self.assertGreater(snap.ram_percent, 0.0)
        self.assertGreater(snap.uptime_sec, 0)
        self.assertGreater(snap.disk_percent, 0.0)

    def test_capability_probe(self) -> None:
        reg = CapabilityRegistry()
        caps = asyncio.run(reg.probe())
        self.assertIn("psi", caps)
        self.assertTrue(caps["psi"])


class TestBackgroundActivity(unittest.TestCase):
    def _tracker(self) -> BackgroundActivityTracker:
        tr = BackgroundActivityTracker()
        tr._proc_ts = float("inf")  # skip real process scans
        return tr

    def test_detects_and_holds_activities(self) -> None:
        tr = self._tracker()
        snap = TelemetrySnapshot(net_rx_kbps=3000.0, disk_write_kbps=9000.0, cpu_percent=10.0)
        acts = tr.update(snap, ["ubuntu.iso.part"], now=100.0)
        kinds = [a["kind"] for a in acts]
        self.assertEqual(kinds, ["download", "disk"])
        self.assertIn("ubuntu.iso", str(acts[0]["label"]))

        # Traffic dips briefly: still shown inside the hold window, gone after it
        quiet = TelemetrySnapshot()
        self.assertEqual(len(tr.update(quiet, [], now=105.0)), 2)
        self.assertEqual(tr.update(quiet, [], now=120.0), [])

    def test_updater_process_beats_generic_cpu(self) -> None:
        tr = self._tracker()
        tr.top_process = ("packagekitd", 30.0)
        acts = tr.update(TelemetrySnapshot(cpu_percent=60.0), now=1.0)
        self.assertEqual(acts[0]["kind"], "updating")
        self.assertNotIn("cpu", [a["kind"] for a in acts])

    def test_showcase_only_when_idle_and_user_away(self) -> None:
        cfg = ConfigStore(Path("/nonexistent/config.yaml"))
        bg = [{"kind": "download", "label": "Downloading 2.0 MB/s", "intensity": 0.4}]

        def build(**snap_kw: object) -> dict:
            return LayeredStateResolver().build_payload(
                cfg=cfg, agy=AntigravityStatus(), media=MediaStatus(), notif=None,
                snap=TelemetrySnapshot(**snap_kw), bus=EventBus(), background=bg,
            )

        away = build(user_idle=True)
        self.assertTrue(away["background"]["active"])
        self.assertEqual(away["mood_text"], "Downloading 2.0 MB/s")
        self.assertFalse(build(user_idle=False)["background"]["active"])
        self.assertFalse(build(user_idle=True, screen_locked=True)["background"]["active"])


class TestHydrationScheduler(unittest.TestCase):
    def test_scheduled_slot_holds_while_locked_and_dismisses(self) -> None:
        import datetime as dt

        bus = EventBus()
        sched = HydrationScheduler(bus, schedule=["09:30", "11:00", "14:00"], reminder_ttl_sec=60.0)
        # Boot at 10:55 (09:30 is >15m ago so skipped, 11:00 is upcoming)
        t0 = dt.datetime(2026, 12, 19, 10, 55)
        self.assertIsNone(sched.poll(TelemetrySnapshot(), now=1000.0, local_dt=t0))

        # 11:00 arrives while laptop is locked -> queued, does not interrupt lock
        t1 = dt.datetime(2026, 12, 19, 11, 0)
        self.assertIsNone(sched.poll(TelemetrySnapshot(screen_locked=True), now=1300.0, local_dt=t1))

        # Laptop unlocks at 11:04 -> fires water reminder!
        t2 = dt.datetime(2026, 12, 19, 11, 4)
        rem = sched.poll(TelemetrySnapshot(screen_locked=False), now=1540.0, local_dt=t2)
        self.assertIsNotNone(rem)
        assert rem is not None
        self.assertEqual(rem.slot, "11:00")
        self.assertIn("2/3", rem.mood_text)

        # User dismisses from phone
        sched.dismiss(drank=True)
        self.assertIsNone(sched.poll(TelemetrySnapshot(), now=1545.0, local_dt=t2))
        st = sched.status(now=1545.0, local_dt=t2)
        self.assertEqual(st["completed_today"], 2)
        self.assertEqual(st["next_slot"], "14:00")
        self.assertFalse(st["active"])


class TestAwayRecap(unittest.TestCase):
    def test_recap_deduplicates_prioritizes_and_excludes_sensitive_events(self) -> None:
        bus = EventBus()
        tracker = AwayRecapTracker(bus, ttl_sec=10.0)

        # User active -> nothing collected
        bus.emit(NormalizedEvent("build.succeeded", "build", {"tool": "gradle"}, ts=10.0))
        self.assertFalse(tracker.poll(user_idle=False, now=11.0)["active"])

        # User goes idle
        self.assertFalse(tracker.poll(user_idle=True, now=100.0)["active"])

        # Emit duplicate agent completions, download with sensitive filename, node blip, and notification (ignored)
        bus.emit(NormalizedEvent("agent.completed", "antigravity", {"session": "abc", "prompt": "secret"}, ts=110.0))
        bus.emit(NormalizedEvent("agent.completed", "antigravity", {"session": "def"}, ts=120.0))
        bus.emit(NormalizedEvent("fs.download_complete", "filesystem", {"name": "secret-tax-return.pdf"}, ts=130.0))
        bus.emit(NormalizedEvent("node.offline", "connector", {"node": "windows"}, ts=140.0))
        bus.emit(NormalizedEvent("node.online", "connector", {"node": "windows"}, ts=150.0))
        bus.emit(NormalizedEvent("notif.received", "notifications", {"app": "Teams", "summary": "Private DM"}, ts=155.0))
        bus.emit(NormalizedEvent("build.failed", "build", {"tool": "./gradlew --secret-token=xyz"}, ts=160.0))

        # User moves mouse on lock screen -> holds until unlocked
        self.assertFalse(tracker.poll(user_idle=False, screen_locked=True, now=170.0)["active"])

        # User unlocks -> recap delivered!
        recap = tracker.poll(user_idle=False, screen_locked=False, now=172.0)
        self.assertTrue(recap["active"])
        self.assertEqual(recap["away_sec"], 72)
        labels = [it["label"] for it in recap["items"]]
        # Build failure prioritized first, command args stripped
        self.assertEqual(labels[0], "Build failed (gradlew)")
        self.assertIn("Antigravity finished 2 tasks", labels)
        self.assertIn("Mesh node windows blipped and reconnected", labels)
        self.assertIn("Download completed", labels)
        # Sensitive strings & notifications must never leak
        joined = " ".join(labels) + " " + str(recap["summary"])
        self.assertNotIn("secret", joined)
        self.assertNotIn("Private DM", joined)

        # Auto-expires after ttl_sec
        self.assertTrue(tracker.poll(user_idle=False, now=178.0)["active"])
        self.assertFalse(tracker.poll(user_idle=False, now=183.0)["active"])

    def test_recap_quiet_welcome_back_and_manual_dismiss(self) -> None:
        bus = EventBus()
        tracker = AwayRecapTracker(bus, ttl_sec=12.0)
        tracker.poll(user_idle=True, now=50.0)
        recap = tracker.poll(user_idle=False, now=95.0)
        self.assertTrue(recap["active"])
        self.assertEqual(recap["items"], [])
        self.assertIn("Welcome back", str(recap["summary"]))
        tracker.dismiss()
        self.assertFalse(tracker.poll(user_idle=False, now=96.0)["active"])


class TestConnectorWatcher(unittest.TestCase):
    def test_emits_online_offline_and_failover(self) -> None:
        bus = EventBus()
        w = ConnectorWatcher(bus)
        w._apply_payload(
            {
                "ok": True,
                "active_node": "linux",
                "nodes": [
                    {"name": "linux", "os": "linux", "online": True, "is_telegram_main": False, "cpu_percent": 3.0},
                    {"name": "windows", "os": "windows", "online": True, "is_telegram_main": True, "cpu_percent": 8.0},
                ],
            }
        )
        self.assertTrue(w.available)
        self.assertEqual(len(w.nodes), 2)
        self.assertEqual(len(bus.events), 0)  # no events on initial baseline

        # Windows goes offline & Linux becomes Telegram Main
        w._apply_payload(
            {
                "ok": True,
                "active_node": "linux",
                "nodes": [
                    {"name": "linux", "os": "linux", "online": True, "is_telegram_main": True, "cpu_percent": 5.0},
                    {"name": "windows", "os": "windows", "online": False, "is_telegram_main": False},
                ],
            }
        )
        ev_types = {e.type for e in bus.events}
        self.assertIn("node.offline", ev_types)
        self.assertIn("node.failover", ev_types)
        snap = w.snapshot(enabled=True)
        self.assertEqual(snap["health"], "degraded")
        self.assertEqual(snap["online_count"], 1)
        self.assertEqual(snap["total_count"], 2)
        self.assertIsNotNone(snap["nodes"][0]["last_heartbeat_ts"])
        self.assertEqual(w.snapshot(enabled=False)["health"], "disabled")


class TestAdbBridge(unittest.TestCase):
    def test_restores_dropped_reverse_without_relaunching(self) -> None:
        bridge = AdbBridge(port=27190, auto_launch=True)
        calls: list[tuple[str, ...]] = []
        reverse_active = False

        async def fake_run(*args: str) -> tuple[int, str]:
            nonlocal reverse_active
            calls.append(args)
            if args == ("devices",):
                return 0, "List of devices attached\nABC123\tdevice\n"
            if args == ("-s", "ABC123", "reverse", "--list"):
                return 0, "UsbFfs tcp:27190 tcp:27190\n" if reverse_active else ""
            if args == ("-s", "ABC123", "reverse", "tcp:27190", "tcp:27190"):
                reverse_active = True
                return 0, ""
            if args[:4] == ("-s", "ABC123", "shell", "am"):
                return 0, "Starting: Intent"
            return 1, "unexpected"

        bridge._run_adb = fake_run  # type: ignore[method-assign]

        # First sync: sets reverse and auto-launches
        asyncio.run(bridge.sync_once())
        self.assertEqual(bridge.connected_devices, ["ABC123"])
        self.assertEqual(sum(1 for c in calls if len(c) >= 4 and c[3] == "am"), 1)

        # Simulate laptop sleep/resume dropping reverse rule while device stays in `adb devices`
        reverse_active = False
        calls.clear()
        asyncio.run(bridge.sync_once())
        self.assertIn(("-s", "ABC123", "reverse", "tcp:27190", "tcp:27190"), calls)
        self.assertEqual(sum(1 for c in calls if len(c) >= 4 and c[3] == "am"), 0)


class TestWebTriggerServer(unittest.TestCase):
    def test_security_sanitization_rate_limit_and_led_state(self) -> None:
        bus = EventBus()
        srv = WebTriggerServer(bus, per_ip_limit=2, per_ip_window_sec=30.0, global_cooldown_sec=2.0)

        # Health endpoint exposes no sensitive info
        st, hdrs, body = srv.process_http_request("GET", "/health", {"origin": "https://mochiron-desu.github.io"}, b"")
        self.assertEqual(st, 200)
        self.assertEqual(body, '{"ok": true}')
        self.assertEqual(hdrs.get("Access-Control-Allow-Origin"), "https://mochiron-desu.github.io")

        # Unknown routes return 404
        st404, _, _ = srv.process_http_request("GET", "/etc/passwd", {}, b"")
        self.assertEqual(st404, 404)

        # Oversized body rejected
        st413, _, _ = srv.process_http_request(
            "POST", "/api/v1/alert", {"content-type": "application/json"}, b"x" * 2000
        )
        self.assertEqual(st413, 413)

        # Valid POST sanitizes HTML/control chars & triggers LED alert
        st200, _, _ = srv.process_http_request(
            "POST",
            "/api/v1/alert",
            {"content-type": "application/json", "cf-connecting-ip": "1.2.3.4"},
            b'{"kind":"alert","message":"<script>Alert!</script>"}',
            now=100.0,
        )
        self.assertEqual(st200, 200)
        led = srv.led_board_state(TelemetrySnapshot(), AntigravityStatus(), MediaStatus(), now=101.0)
        self.assertEqual(led["mode"], "alert")
        self.assertEqual(led["text"], "SCRIPTALERT!/SCRIPT")
        self.assertTrue(led["buzzer"])

        # Call active suppresses audible buzzer while keeping visual alert
        led_call = srv.led_board_state(TelemetrySnapshot(mic_active=True), AntigravityStatus(), MediaStatus(), now=101.0)
        self.assertEqual(led_call["mode"], "alert")
        self.assertFalse(led_call["buzzer"])

        # Duplicate X-Relay-Delivery-ID is deduplicated cleanly with 200
        st_dup, _, dup_body = srv.process_http_request(
            "POST",
            "/api/v1/alert",
            {
                "content-type": "application/json",
                "x-forwarded-for": "203.0.113.10",
                "x-relay-delivery-id": "delivery-1",
            },
            b'{"kind":"alert","message":"ONCE"}',
            peer_ip="127.0.0.1",
            now=110.0,
        )
        self.assertEqual(st_dup, 200)
        st_dup2, _, dup_body2 = srv.process_http_request(
            "POST",
            "/api/v1/alert",
            {
                "content-type": "application/json",
                "x-forwarded-for": "203.0.113.10",
                "x-relay-delivery-id": "delivery-1",
            },
            b'{"kind":"alert","message":"ONCE"}',
            peer_ip="127.0.0.1",
            now=111.0,
        )
        self.assertEqual(st_dup2, 200)
        self.assertIn("deduplicated", dup_body2)

        # Untrusted non-loopback peer cannot spoof X-Forwarded-For
        self.assertEqual(
            srv._resolve_client_ip({"x-forwarded-for": "203.0.113.99"}, "198.51.100.5"),
            "198.51.100.5",
        )

        # Global cooldown + per-IP limit enforce 429
        st429, _, _ = srv.process_http_request(
            "POST",
            "/api/v1/alert",
            {"content-type": "application/json", "cf-connecting-ip": "1.2.3.4"},
            b'{"kind":"alert"}',
            now=101.5,
        )
        self.assertEqual(st429, 429)

        # Alert persists across time and while screen is locked until explicitly dismissed
        led_later = srv.led_board_state(TelemetrySnapshot(), AntigravityStatus(), MediaStatus(), now=10_000.0)
        self.assertEqual(led_later["mode"], "alert")
        led_locked = srv.led_board_state(
            TelemetrySnapshot(screen_locked=True), AntigravityStatus(), MediaStatus(), now=10_001.0
        )
        self.assertEqual(led_locked["mode"], "alert")
        self.assertTrue(led_locked["buzzer"])

        # Dismiss restores ambient info mode
        srv.dismiss_alert()
        led_after = srv.led_board_state(TelemetrySnapshot(cpu_percent=42.0), AntigravityStatus(), MediaStatus(), now=10_002.0)
        self.assertEqual(led_after["mode"], "info")
        self.assertEqual(led_after["text"], "CPU 42%")


class TestSensesTelemetry(unittest.TestCase):
    def test_session_minutes_and_build_fail_streak(self) -> None:
        from daemon.watchers.dev_hooks import DevHooksWatcher

        bus = EventBus()
        watcher = DevHooksWatcher(bus, session_idle_reset_min=2.0, activity_days=35)

        watcher.note_activity(True, now=1000.0)
        watcher.note_activity(True, now=1060.0)
        self.assertAlmostEqual(watcher.session_minutes_at(now=1120.0), 2.0, places=2)

        # Idle gap >= 2 minutes resets session
        watcher.note_activity(False, now=1190.0)
        self.assertEqual(watcher.session_minutes_at(now=1190.0), 0.0)

        # Build fail streak increments and resets on success
        watcher._process_hook_msg({"type": "build.failed", "data": {"tool": "gradle"}})
        watcher._process_hook_msg({"type": "build.failed", "data": {"tool": "gradle"}})
        self.assertEqual(watcher.build_fail_streak, 2)
        watcher._process_hook_msg({"type": "build.succeeded", "data": {"tool": "gradle"}})
        self.assertEqual(watcher.build_fail_streak, 0)

        snap = TelemetrySnapshot()
        watcher.apply_to(snap, now=1190.0)
        self.assertEqual(len(snap.activity_35d), 35)
        self.assertEqual(snap.build_fail_streak, 0)

    def test_senses_payload_and_agent_phase_mapping(self) -> None:
        from daemon.watchers.antigravity import map_agent_phase

        self.assertEqual(map_agent_phase(AntigravityStatus(state="idle", phase="idle")), "idle")
        self.assertEqual(map_agent_phase(AntigravityStatus(state="working", phase="reading")), "reading")
        self.assertEqual(map_agent_phase(AntigravityStatus(state="working", phase="coding")), "editing")
        self.assertEqual(map_agent_phase(AntigravityStatus(state="working", phase="executing")), "running")
        self.assertEqual(map_agent_phase(AntigravityStatus(state="approval_needed", phase="approval")), "waiting")
        self.assertEqual(map_agent_phase(AntigravityStatus(state="working", phase="unknown")), "thinking")

        snap = TelemetrySnapshot(session_minutes=12.4, build_fail_streak=3, commits_today=4)
        payload = LayeredStateResolver().build_payload(
            cfg=ConfigStore(Path("/nonexistent/config.yaml")),
            agy=AntigravityStatus(state="working", phase="coding"),
            media=MediaStatus(),
            notif=None,
            snap=snap,
            bus=EventBus(),
            weather=WeatherStatus(
                condition="clear",
                is_day=True,
                sunrise_min=390,
                sunset_min=1110,
                wind_speed_kmh=14.2,
                wind_dir_deg=180,
                weather_code=0,
            ),
        )
        senses = payload["senses"]
        self.assertEqual(senses["sunrise"], "06:30")
        self.assertEqual(senses["sunset"], "18:30")
        self.assertEqual(senses["wind_speed_kmh"], 14.2)
        self.assertEqual(senses["agent_phase"], "editing")
        self.assertEqual(senses["build_fail_streak"], 3)
        self.assertEqual(senses["commits_today"], 4)
        self.assertEqual(len(senses["activity_35d"]), 35)


class TestAgentWatchers(unittest.TestCase):
    def test_codex_rollout_phases_and_completion_event(self) -> None:
        import json
        import os
        import tempfile
        from daemon.watchers.agents import inspect_codex, merge_agent_statuses

        with tempfile.TemporaryDirectory() as tmp:
            sessions = Path(tmp) / "sessions"
            day = sessions / "2026" / "12" / "21"
            day.mkdir(parents=True)
            rollout = day / "rollout-2026-12-21T10-00-00-01a29410-e82d-7093-8ab4-af780f62dff1.jsonl"

            def write(rows: list[dict], age_sec: float = 0.5) -> None:
                rollout.write_text("\n".join(json.dumps(r) for r in rows) + "\n")
                ts = time.time() - age_sec
                os.utime(rollout, (ts, ts))

            def ri(payload: dict) -> dict:
                return {"type": "response_item", "payload": payload}

            def ev(ptype: str) -> dict:
                return {"type": "event_msg", "payload": {"type": ptype}}

            call = ri(
                {
                    "type": "custom_tool_call",
                    "name": "exec",
                    "call_id": "c1",
                    "input": 'const r = await tools.exec_command({cmd:"pytest -q",workdir:"/tmp"})',
                }
            )
            write([ev("task_started"), call], age_sec=0.5)
            st = inspect_codex(sessions, now=time.time())
            self.assertEqual((st.state, st.phase, st.source, st.current_tool), ("working", "testing", "codex", "exec"))

            out = ri({"type": "custom_tool_call_output", "call_id": "c1", "output": "ok"})
            write([ev("task_started"), call, out], age_sec=1.0)
            st = inspect_codex(sessions, now=time.time())
            self.assertEqual((st.state, st.phase, st.detail), ("working", "testing", "Running pytest"))

            os.utime(rollout, (time.time() - 7.0, time.time() - 7.0))
            st = inspect_codex(sessions, now=time.time())
            self.assertEqual((st.state, st.phase), ("working", "thinking"))

            write(
                [
                    ev("task_started"),
                    ri({"type": "function_call", "name": "request_user_input_async", "call_id": "c2"}),
                ],
                age_sec=3.0,
            )
            st = inspect_codex(sessions, now=time.time())
            self.assertEqual((st.state, st.phase, st.detail), ("approval_needed", "approval", "Waiting for your input"))

            write([ev("task_started")], age_sec=0.5)
            inspect_codex(sessions, now=time.time())
            bus = EventBus()
            write([ev("task_started"), ri({"type": "message", "role": "assistant", "phase": "final_answer", "content": []})], age_sec=0.5)
            st = inspect_codex(sessions, bus=bus, now=time.time())
            self.assertEqual((st.state, st.phase), ("idle", "idle"))
            completed = [e for e in bus.events if e.type == "agent.completed"]
            self.assertEqual(len(completed), 1)
            self.assertEqual(completed[0].source, "codex")
            self.assertEqual(completed[0].data.get("agent"), "Codex")

            merged = merge_agent_statuses(
                [
                    AntigravityStatus(
                        state="working", active_sessions=1, phase="coding", detail="Editing",
                        source="antigravity", last_activity_ts=100.0,
                    ),
                    AntigravityStatus(
                        state="approval_needed", active_sessions=2, phase="approval", detail="Waiting",
                        source="codex", last_activity_ts=90.0,
                    ),
                ]
            )
            self.assertEqual((merged.state, merged.source, merged.active_sessions), ("approval_needed", "codex", 3))
            tie = merge_agent_statuses(
                [
                    AntigravityStatus(state="working", source="antigravity", last_activity_ts=200.0, active_sessions=1),
                    AntigravityStatus(state="working", phase="executing", detail="Running", source="freebuff", last_activity_ts=250.0, active_sessions=1),
                ]
            )
            self.assertEqual((tie.state, tie.source, tie.active_sessions), ("working", "freebuff", 2))

    def test_freebuff_device_ops_and_sqlite_states(self) -> None:
        import json
        import os
        import sqlite3
        import tempfile
        from daemon.watchers.agents import inspect_freebuff

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)

            # .started with no .json -> command currently running
            d1 = root / "desktop1"
            ops = d1 / "state.json.device-operations"
            ops.mkdir(parents=True)
            stem = "a" * 64
            started = ops / f"{stem}.started"
            started.write_text("hash")
            ts = time.time() - 1.0
            os.utime(started, (ts, ts))
            os.utime(ops, (ts, ts))
            st = inspect_freebuff(d1, now=time.time())
            self.assertEqual((st.state, st.phase, st.source), ("working", "executing", "freebuff"))

            # completed op json -> hold phase parsed from command
            d2 = root / "desktop2"
            ops2 = d2 / "state.json.device-operations"
            ops2.mkdir(parents=True)
            stem2 = "b" * 64
            (ops2 / f"{stem2}.started").write_text("hash")
            (ops2 / f"{stem2}.json").write_text(
                json.dumps(
                    {
                        "kind": "value",
                        "value": [{"type": "json", "value": {"command": "pytest tests", "stdout": "", "exitCode": 0}}],
                    }
                )
            )
            ts2 = time.time() - 1.0
            for name in ops2.iterdir():
                os.utime(name, (ts2, ts2))
            os.utime(ops2, (ts2, ts2))
            st = inspect_freebuff(d2, now=time.time())
            self.assertEqual((st.state, st.phase, st.detail), ("working", "testing", "Running pytest"))

            # SQLite open/running thread -> working/thinking
            d3 = root / "desktop3"
            proj = d3 / "projects" / "proj1"
            proj.mkdir(parents=True)
            db = proj / "desktop-v2.db"
            conn = sqlite3.connect(db)
            conn.execute(
                "CREATE TABLE threads (id TEXT, status TEXT, turn_state TEXT, attention_reason TEXT, "
                "title TEXT, last_prompt_at REAL, last_turn_finished_at REAL)"
            )
            conn.execute(
                "INSERT INTO threads VALUES ('t1', 'open', 'running', NULL, 'the-thing', ?, NULL)",
                (time.time() * 1000.0,),
            )
            conn.commit()
            conn.close()
            st = inspect_freebuff(d3, now=time.time())
            self.assertEqual((st.state, st.phase, st.source), ("working", "thinking", "freebuff"))
            self.assertEqual(st.detail, "Working on the-thing")

            # attention_reason set -> approval_needed
            conn = sqlite3.connect(db)
            conn.execute(
                "INSERT INTO threads VALUES ('t2', 'open', 'idle', 'awaiting_approval', 'other', ?, NULL)",
                (time.time() * 1000.0,),
            )
            conn.commit()
            conn.close()
            st = inspect_freebuff(d3, now=time.time())
            self.assertEqual((st.state, st.phase, st.detail), ("approval_needed", "approval", "Waiting for your input"))


class TestRelayAckAndDaemonCommands(unittest.TestCase):
    def test_relay_replay_bypasses_local_rate_limit_and_tracks_latest_delivery_id(self) -> None:
        from daemon.watchers.web_trigger import WebTriggerServer

        bus = EventBus()
        srv = WebTriggerServer(bus, per_ip_limit=1, per_ip_window_sec=60.0, global_cooldown_sec=6.0)

        # Back-to-back replayed alerts from local relay_client (loopback + X-Relay-Delivery-ID + no Origin)
        st1, _, _ = srv.process_http_request(
            "POST",
            "/api/v1/alert",
            {
                "content-type": "application/json",
                "cf-connecting-ip": "203.0.113.9",
                "x-relay-delivery-id": "deliv-1",
            },
            b'{"kind":"alert","message":"DRINK WATER","alias":"S"}',
            peer_ip="127.0.0.1",
            now=1000.0,
        )
        st2, _, _ = srv.process_http_request(
            "POST",
            "/api/v1/alert",
            {
                "content-type": "application/json",
                "cf-connecting-ip": "203.0.113.9",
                "x-relay-delivery-id": "deliv-2",
            },
            b'{"kind":"alert","message":"CHECK PC","alias":"S"}',
            peer_ip="127.0.0.1",
            now=1000.01,
        )
        self.assertEqual(st1, 200)
        self.assertEqual(st2, 200)
        led = srv.led_board_state(TelemetrySnapshot(), AntigravityStatus(), MediaStatus(), now=1001.0)
        self.assertEqual(led["text"], "S: CHECK PC")
        self.assertEqual(srv.dismiss_alert(), "deliv-2")
        self.assertIsNone(srv.dismiss_alert())

        # Browser requests (with Origin header) on loopback still obey rate limit
        st3, _, _ = srv.process_http_request(
            "POST",
            "/api/v1/alert",
            {
                "content-type": "application/json",
                "origin": "http://localhost:8000",
                "x-relay-delivery-id": "spoofed-1",
            },
            b'{"kind":"alert","message":"ALERT!"}',
            peer_ip="127.0.0.1",
            now=2000.0,
        )
        st4, _, _ = srv.process_http_request(
            "POST",
            "/api/v1/alert",
            {
                "content-type": "application/json",
                "origin": "http://localhost:8000",
                "x-relay-delivery-id": "spoofed-2",
            },
            b'{"kind":"alert","message":"ALERT!"}',
            peer_ip="127.0.0.1",
            now=2001.0,
        )
        self.assertEqual(st3, 200)
        self.assertEqual(st4, 429)

        # Finite TTL expiry clears _active_delivery_id
        srv.trigger_alert("TEMP", ttl_sec=5.0, now=3000.0, delivery_id="deliv-ttl")
        srv.led_board_state(TelemetrySnapshot(), AntigravityStatus(), MediaStatus(), now=3010.0)
        self.assertIsNone(srv.dismiss_alert())

    def test_relay_client_queues_dismiss_and_deduplicates_status(self) -> None:
        import json
        from daemon.watchers.relay_client import CloudflareRelayClient

        sent: list[dict] = []

        class FakeWs:
            def __init__(self, fail: bool = False) -> None:
                self.fail = fail

            async def send(self, raw: str) -> None:
                if self.fail:
                    raise RuntimeError("socket closed")
                sent.append(json.loads(raw))

        async def scenario() -> None:
            client = CloudflareRelayClient(relay_url="wss://example.workers.dev/connect", relay_token="tok")
            # While disconnected, dismiss is queued and status is remembered
            await client.send_status("at_desk")
            await client.send_dismiss("alert-abc")
            self.assertEqual(sent, [])

            # Connect fake ws (simulating _loop reconnect flush)
            client._ws = FakeWs()
            client._last_sent_status = None
            await client.send_status(client._current_status or "at_desk")
            await client._flush_pending_dismissals()
            # Duplicate status is not resent
            await client.send_status("at_desk")
            await client.send_status("in_call", "In a call")

            self.assertEqual(
                sent,
                [
                    {"type": "status", "status": "at_desk", "activity": ""},
                    {"type": "dismiss", "id": "alert-abc"},
                    {"type": "status", "status": "in_call", "activity": "In a call"},
                ],
            )
            self.assertEqual(len(client._pending_dismissals), 0)

        asyncio.run(scenario())

    def test_daemon_dismiss_command_wiring(self) -> None:
        from daemon.main import TheThingDaemon

        root = Path(__file__).resolve().parent.parent
        daemon = TheThingDaemon(root / "config.yaml")
        daemon.web_trigger.trigger_alert("ALERT!", now=100.0, delivery_id="deliv-xyz")

        async def run_cmd() -> None:
            await daemon._handle_command(None, '{"cmd":"dismiss_led_alert"}')  # type: ignore[arg-type]

        asyncio.run(run_cmd())
        self.assertIn("deliv-xyz", daemon.relay_client._pending_dismissals)

    def test_mobile_face_presence_lease_only_extends_while_unlocked(self) -> None:
        from daemon.main import TheThingDaemon

        root = Path(__file__).resolve().parent.parent
        daemon = TheThingDaemon(root / "config.yaml")
        daemon.snap.screen_locked = False
        daemon.snap.system_suspending = False

        async def run_cmd() -> None:
            await daemon._handle_command(None, '{"cmd":"face_presence","present":true}')  # type: ignore[arg-type]

        before = time.time()
        asyncio.run(run_cmd())
        self.assertGreaterEqual(daemon._mobile_face_until, before + 7.9)
        self.assertLessEqual(daemon._mobile_face_until, time.time() + 8.0)

        daemon._mobile_face_until = 0.0
        daemon.snap.screen_locked = True
        asyncio.run(run_cmd())
        self.assertEqual(daemon._mobile_face_until, 0.0)

    def test_face_present_keeps_idle_at_the_desk(self) -> None:
        root = Path(__file__).resolve().parent.parent
        cfg = ConfigStore(root / "config.yaml")
        resolver = LayeredStateResolver()
        bus = EventBus()
        snap = TelemetrySnapshot(window_category="ide", user_idle=False, face_present=True)
        payload = resolver.build_payload(
            cfg=cfg,
            agy=AntigravityStatus(),
            media=MediaStatus(),
            notif=None,
            snap=snap,
            bus=bus,
        )
        self.assertEqual(payload["primary_state"], "idle")
        self.assertEqual(payload["mood_text"], "At the Desk")
        self.assertEqual(payload["layers"]["base"], "idle")

    def test_antigravity_watcher_phases_and_cross_dir_lookup(self) -> None:
        import json
        import os
        import tempfile
        from daemon.watchers.antigravity import inspect_antigravity, map_agent_phase

        with tempfile.TemporaryDirectory() as tmp:
            cli_dir = Path(tmp) / "antigravity-cli"
            ide_dir = Path(tmp) / "antigravity"
            (cli_dir / "presence").mkdir(parents=True)
            conv_id = "conv-test-1234"
            (cli_dir / "presence" / f"{conv_id}.lock").write_text("")
            log_dir = ide_dir / "brain" / conv_id / ".system_generated" / "logs"
            log_dir.mkdir(parents=True)
            transcript = log_dir / "transcript.jsonl"

            def write_entries(rows: list[dict], age_sec: float = 0.5) -> None:
                transcript.write_text("\n".join(json.dumps(r) for r in rows) + "\n")
                ts = time.time() - age_sec
                os.utime(transcript, (ts, ts))

            # 1. USER_INPUT -> thinking
            write_entries([{"type": "USER_INPUT", "content": "fix bug"}], age_sec=1.0)
            st = inspect_antigravity([cli_dir, ide_dir])
            self.assertEqual((st.state, map_agent_phase(st), st.detail), ("working", "thinking", "Thinking..."))

            # 2. Fast read_file followed by GENERIC tool output -> holds 'reading' + filename
            write_entries(
                [
                    {"type": "USER_INPUT", "content": "fix bug"},
                    {
                        "type": "PLANNER_RESPONSE",
                        "tool_calls": [
                            {"name": "update_focus", "args": {"focus": "Checking room code"}},
                            {"name": "read_file", "args": {"Path": "/tmp/Room.kt"}},
                        ],
                    },
                    {"type": "GENERIC", "content": "ok"},
                    {"type": "GENERIC", "content": "file contents"},
                ],
                age_sec=1.5,
            )
            st = inspect_antigravity([cli_dir, ide_dir])
            self.assertEqual((st.state, map_agent_phase(st), st.detail), ("working", "reading", "Reading Room.kt"))

            # 3. After tool hold window (>4.5s) while LLM reasons -> transitions to 'thinking' with focus text
            os.utime(transcript, (time.time() - 7.0, time.time() - 7.0))
            st = inspect_antigravity([cli_dir, ide_dir])
            self.assertEqual((st.state, map_agent_phase(st), st.detail), ("working", "thinking", "Checking room code"))

            # 4. edit_file + GENERIC -> 'editing' + filename
            write_entries(
                [
                    {
                        "type": "PLANNER_RESPONSE",
                        "tool_calls": [{"name": "edit_file", "args": {"Path": "/app/ThingScreen.kt"}}],
                    },
                    {"type": "GENERIC", "content": "Applied edit"},
                ],
                age_sec=1.0,
            )
            st = inspect_antigravity([cli_dir, ide_dir])
            self.assertEqual((st.state, map_agent_phase(st), st.detail), ("working", "editing", "Editing ThingScreen.kt"))

            # 5. Final PLANNER_RESPONSE without tool_calls -> 'idle'
            write_entries([{"type": "PLANNER_RESPONSE", "tool_calls": []}], age_sec=0.5)
            st = inspect_antigravity([cli_dir, ide_dir])
            self.assertEqual((st.state, map_agent_phase(st)), ("idle", "idle"))

    def test_workstation_lock_overrides_mic_approval_and_notifs(self) -> None:
        from daemon.watchers.notifications import NotificationEvent

        snap = TelemetrySnapshot(
            screen_locked=True,
            mic_active=True,
            cpu_percent=92.0,
            ram_percent=85.0,
        )
        payload = LayeredStateResolver().build_payload(
            cfg=ConfigStore(Path("/nonexistent/config.yaml")),
            agy=AntigravityStatus(state="approval_needed", phase="approval", detail="Pending: run_command"),
            media=MediaStatus(playing=True, title="Song", artist="Artist"),
            notif=NotificationEvent(app="Teams", summary="Ping", body="Hi", is_teams=True, timestamp=time.time()),
            snap=snap,
            bus=EventBus(),
        )
        self.assertEqual(payload["primary_state"], "sleeping")
        self.assertEqual(payload["layers"]["base"], "sleeping")
        self.assertTrue(payload["system"]["screen_locked"])

    def test_docs_pwa_installability_contract(self) -> None:
        import json

        docs_dir = Path(__file__).resolve().parent.parent / "docs"
        html = (docs_dir / "index.html").read_text(encoding="utf-8")
        manifest = json.loads((docs_dir / "manifest.webmanifest").read_text(encoding="utf-8"))
        sw = (docs_dir / "sw.js").read_text(encoding="utf-8")

        self.assertEqual(manifest["name"], "The Thing")
        self.assertEqual(manifest["short_name"], "The Thing")
        self.assertEqual(manifest["display"], "standalone")
        self.assertEqual(manifest["start_url"], "./")
        sizes = {icon["sizes"] for icon in manifest["icons"]}
        self.assertTrue({"192x192", "512x512"}.issubset(sizes))
        for icon in manifest["icons"]:
            icon_path = docs_dir / icon["src"].removeprefix("./")
            self.assertTrue(icon_path.is_file(), f"Missing icon {icon_path}")
            self.assertTrue(icon_path.read_bytes().startswith(b"\x89PNG\r\n\x1a\n"))

        self.assertIn("<title>The Thing</title>", html)
        self.assertIn("SESSION_TTL_MS = 30 * 60 * 1000", html)
        self.assertIn('"X-Thing-Session": sessionToken', html)
        self.assertIn('localStorage.removeItem(LEGACY_PASS_KEY)', html)
        self.assertNotIn("localStorage.setItem(PASS_KEY", html)
        self.assertIn('rel="manifest" href="./manifest.webmanifest"', html)
        self.assertIn("worker-src 'self'", html)
        self.assertIn("manifest-src 'self'", html)
        self.assertIn("beforeinstallprompt", html)
        self.assertIn("serviceWorker.register", html)
        self.assertNotIn("ttl_sec", html)
        self.assertIn('addEventListener("fetch"', sw)

        worker_js = (docs_dir.parent / "cloudflare-relay" / "src" / "index.js").read_text(encoding="utf-8")
        self.assertIn("const SESSION_TTL_MS = 30 * 60 * 1000;", worker_js)
        self.assertIn("CREATE TABLE IF NOT EXISTS sessions", worker_js)
        self.assertIn('url.pathname === "/api/v1/logout"', worker_js)
        self.assertIn("X-Thing-Session", worker_js)


class TestApprovalsAndWifi(unittest.TestCase):
    def test_approval_store_waits_for_phone_and_fails_open(self) -> None:
        from daemon.watchers.approvals import ApprovalStore

        async def answered() -> tuple[str | None, dict]:
            store = ApprovalStore(timeout_sec=10.0, has_phone=lambda: True)
            task = asyncio.create_task(
                store.ask(
                    source="codex",
                    tool="Bash",
                    detail="rm -rf build",
                    project="proj",
                    cwd="/tmp/proj",
                    high_risk=True,
                )
            )
            await asyncio.sleep(0.02)
            snap = store.snapshot()
            self.assertEqual(len(snap), 1)
            self.assertEqual(snap[0]["source"], "codex")
            self.assertTrue(snap[0]["high_risk"])
            self.assertTrue(store.decide(snap[0]["id"], "deny"))
            return await task, snap[0]

        decision, _ = asyncio.run(answered())
        self.assertEqual(decision, "deny")

        no_phone = ApprovalStore(timeout_sec=10.0, has_phone=lambda: False)
        res = asyncio.run(no_phone.ask(source="codex", tool="Bash", detail="ls", project="p", cwd="", high_risk=True))
        self.assertIsNone(res)

    def test_approval_hook_shapes(self) -> None:
        from daemon.watchers.approvals import format_hook_response, normalize_hook_request

        req = normalize_hook_request(
            "antigravity",
            {
                "hookEventName": "PreToolUse",
                "conversationId": "c1",
                "toolCall": {
                    "name": "ask_question",
                    "args": {"questions": [{"question": "Deploy now?", "options": ["Yes", "No"]}]},
                },
            },
        )
        self.assertIsNotNone(req)
        assert req is not None
        self.assertEqual(req["tool"], "ask_question")
        self.assertEqual(req["detail"], "Deploy now?")
        self.assertEqual(format_hook_response("antigravity", "allow"), {"decision": "auto_approve"})
        self.assertEqual(format_hook_response("antigravity", "deny")["decision"], "deny")
        # Normal tool calls and file edits must not trigger phone confirmation cards.
        for ignored in ("run_command", "write_file", "edit_file", "call_mcp_tool", "browser_navigate"):
            self.assertIsNone(
                normalize_hook_request(
                    "antigravity",
                    {
                        "hookEventName": "PreToolUse",
                        "toolCall": {"name": ignored, "args": {"Path": "/tmp/a.py"}},
                    },
                )
            )
        codex_req = normalize_hook_request(
            "codex",
            {"tool_name": "Read", "tool_input": {"file_path": "/tmp/a.py"}, "cwd": "/tmp/proj"},
        )
        self.assertIsNotNone(codex_req)
        assert codex_req is not None
        self.assertFalse(codex_req["high_risk"])
        self.assertEqual(codex_req["project"], "proj")
        allow = format_hook_response("codex", "allow")
        assert allow is not None
        self.assertEqual(
            allow["hookSpecificOutput"]["decision"]["behavior"], "allow"
        )
        deny = format_hook_response("codex", "deny")
        assert deny is not None
        self.assertEqual(deny["hookSpecificOutput"]["decision"]["behavior"], "deny")
        self.assertIsNone(format_hook_response("claude", "invalid"))

    def test_hook_install_preserves_user_entries_and_removes(self) -> None:
        import json
        import tempfile

        from daemon.watchers.approvals import configure_hook, hook_status

        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            codex_path = tmp / "codex-hooks.json"
            codex_path.write_text(
                json.dumps({"hooks": {"PreToolUse": [{"hooks": [{"type": "command", "command": "mine"}]}]}}),
                encoding="utf-8",
            )
            configure_hook("codex", install=True, port=27192, timeout_sec=120, path=codex_path)
            data = json.loads(codex_path.read_text(encoding="utf-8"))
            self.assertIn("PreToolUse", data["hooks"])
            perms = data["hooks"]["PermissionRequest"]
            self.assertIn("27192/api/hooks/codex/permission", json.dumps(perms))
            self.assertTrue((tmp / "codex-hooks.json.thething.bak").is_file())
            status = hook_status(27192, {"codex": codex_path})
            self.assertTrue(status[0]["installed"])
            configure_hook("codex", install=False, port=27192, timeout_sec=120, path=codex_path)
            data = json.loads(codex_path.read_text(encoding="utf-8"))
            self.assertNotIn("PermissionRequest", data["hooks"])
            self.assertIn("PreToolUse", data["hooks"])

            anti_path = tmp / "hooks.json"
            configure_hook("antigravity", install=True, port=27192, timeout_sec=120, path=anti_path)
            data = json.loads(anti_path.read_text(encoding="utf-8"))
            self.assertIn("thething-approvals", data)
            self.assertIn("PreToolUse", data["thething-approvals"])
            matcher = data["thething-approvals"]["PreToolUse"][0]["matcher"]
            self.assertEqual(matcher, "ask_question|ask_permission")
            configure_hook("antigravity", install=False, port=27192, timeout_sec=120, path=anti_path)
            data = json.loads(anti_path.read_text(encoding="utf-8"))
            self.assertNotIn("thething-approvals", data)

    def test_wifi_pairing_code_is_single_use_and_expires(self) -> None:
        import tempfile

        from daemon.watchers.wifi_link import WifiLinkServer, parse_pairing_link

        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            srv = WifiLinkServer(
                port=27193,
                code_ttl_sec=300.0,
                state_path=tmp / "wifi.json",
                tls_dir=tmp / "tls",
            )
            srv.ssl_context()
            self.assertEqual(len(srv.fingerprint), 64)
            info = srv.create_pairing(now=100.0)
            parsed = parse_pairing_link(info["link"])
            self.assertEqual(parsed["code"], info["code"])
            self.assertEqual(parsed["fp"], srv.fingerprint)
            self.assertEqual(parsed["port"], 27193)
            self.assertTrue(parsed["hosts"])

            token = srv.claim_code(info["code"], now=101.0)
            self.assertIsNotNone(token)
            assert token is not None
            self.assertTrue(srv.verify_token(token))
            self.assertIsNone(srv.claim_code(info["code"], now=102.0))
            self.assertFalse(srv.verify_token("wrong"))

            info2 = srv.create_pairing(now=200.0)
            self.assertIsNone(srv.claim_code(info2["code"], now=1000.0))

            reloaded = WifiLinkServer(port=27193, state_path=tmp / "wifi.json", tls_dir=tmp / "tls")
            self.assertTrue(reloaded.verify_token(token))


class TestRulesAndNotify(unittest.TestCase):
    def test_rules_fire_once_debounce_hold_and_led(self) -> None:
        from daemon.rules import RuleEngine

        eng = RuleEngine(
            [
                {
                    "id": "hot",
                    "when": {"cpu_percent_above": 80},
                    "then": [{"action": "notify", "title": "Laptop hot", "text": "Cool down"}],
                    "for_sec": 2,
                    "hold_sec": 4,
                    "cooldown_sec": 10,
                },
                {"id": "bad", "when": {"nope": 1}, "then": [{"action": "notify"}]},
            ]
        )
        active, fired = eng.update({"cpu_percent": 90}, now=100.0)
        self.assertEqual(fired, [])
        active, fired = eng.update({"cpu_percent": 90}, now=101.9)
        self.assertEqual(fired, [])
        active, fired = eng.update({"cpu_percent": 90}, now=102.0)
        self.assertEqual([f["action"] for f in fired], ["notify"])
        self.assertIn("hot", active)
        active, fired = eng.update({"cpu_percent": 90}, now=103.0)
        self.assertEqual(fired, [])
        # Condition clears but holds for 4 s before the rule ends.
        active, fired = eng.update({"cpu_percent": 10}, now=110.0)
        self.assertIn("hot", active)
        active, fired = eng.update({"cpu_percent": 10}, now=113.9)
        self.assertIn("hot", active)
        active, fired = eng.update({"cpu_percent": 10}, now=114.1)
        self.assertNotIn("hot", active)

        led = RuleEngine(
            [
                {
                    "id": "approve",
                    "when": {"agent_state": "approval_needed"},
                    "then": [{"action": "led", "text": "APPROVE"}],
                }
            ]
        )
        active, fired = led.update({"agent_state": "approval_needed"}, now=10.0)
        self.assertIn("approve", active)
        self.assertEqual(led.led_text(active), "APPROVE")
        active, _ = led.update({"agent_state": "idle"}, now=20.0)
        self.assertIn("approve", active)  # held for hold_sec (4 s) after the condition clears
        active, _ = led.update({"agent_state": "idle"}, now=24.1)
        self.assertEqual(active, [])

    def test_notify_endpoint_queues_and_redacts_toast(self) -> None:
        import json

        bus = EventBus()
        srv = WebTriggerServer(bus, global_cooldown_sec=1.0, per_ip_limit=5)
        status, _, body = srv.process_http_request(
            "POST",
            "/api/v1/notify",
            {"content-type": "application/json"},
            json.dumps({"title": "CI", "text": "All tests passed on main", "app": "GitHub", "seconds": 5}).encode(),
            now=100.0,
        )
        self.assertEqual(status, 200)
        self.assertTrue(json.loads(body)["ok"])
        toast = srv.toast_state(now=101.0)
        self.assertIsNotNone(toast)
        assert toast is not None
        self.assertEqual(toast["title"], "CI")
        self.assertFalse(toast["locked"])
        masked = srv.toast_state(now=101.0, redact=True)
        assert masked is not None
        self.assertTrue(masked["locked"])
        self.assertEqual(masked["title"], "New notification")
        self.assertEqual(masked["text"], "")
        self.assertIsNone(srv.toast_state(now=106.0))
        status413, _, _ = srv.process_http_request(
            "POST", "/api/v1/notify", {"content-type": "application/json"}, b"x" * 5000, now=110.0
        )
        self.assertEqual(status413, 413)

    def test_payload_redacts_notifications_while_locked_and_prioritizes_approvals(self) -> None:
        cfg = ConfigStore(Path("/nonexistent/config.yaml"))
        notif = NotificationEvent(app="Teams", summary="Secret DM", body="private", is_teams=True, timestamp=time.time())
        locked = LayeredStateResolver().build_payload(
            cfg=cfg,
            agy=AntigravityStatus(),
            media=MediaStatus(),
            notif=notif,
            snap=TelemetrySnapshot(screen_locked=True),
            bus=EventBus(),
            notif_history=[{"app": "Teams", "summary": "Secret DM", "is_teams": True, "ts": 1.0}],
            toast={"id": "t1", "app": "CI", "title": "Secret title", "text": "secret", "wake": True, "expires_at": 99.0},
        )
        self.assertTrue(locked["notification"]["locked"])
        self.assertEqual(locked["notification"]["summary"], "New notification")
        self.assertEqual(locked["notification"]["body"], "")
        self.assertEqual(locked["notification_history"], [])
        self.assertTrue(locked["toast"]["locked"])
        self.assertEqual(locked["toast"]["title"], "New notification")
        self.assertEqual(locked["toast"]["text"], "")

        unlocked = LayeredStateResolver().build_payload(
            cfg=cfg,
            agy=AntigravityStatus(),
            media=MediaStatus(),
            notif=notif,
            snap=TelemetrySnapshot(),
            bus=EventBus(),
            approvals=[{"id": "a1", "source": "codex", "project": "proj", "tool": "Bash", "detail": "pytest", "high_risk": True, "created_at": 1.0, "expires_at": 2.0, "remaining_sec": 1.0}],
            toast={"id": "t2", "app": "CI", "title": "CI", "text": "green", "wake": True, "expires_at": 99.0},
            rules_active=["hot"],
        )
        self.assertEqual(unlocked["primary_state"], "approval_needed")
        self.assertEqual(unlocked["approvals"]["count"], 1)
        self.assertEqual(unlocked["rules"]["active"], ["hot"])
        self.assertFalse(unlocked["toast"]["locked"])
        self.assertEqual(unlocked["toast"]["title"], "CI")
        self.assertEqual(unlocked["notification"]["summary"], "Secret DM")

    def test_adb_trust_migrates_then_holds_new_phones(self) -> None:
        import tempfile

        class FakeAdb(AdbBridge):
            def __init__(self, devices: list[str], **kwargs: object) -> None:
                super().__init__(27190, auto_launch=False, **kwargs)
                self.devices = devices

            async def _run_adb(self, *args: str) -> tuple[int, str]:
                if args and args[0] == "devices":
                    return 0, "List of devices attached\n" + "".join(f"{s}\tdevice\n" for s in self.devices)
                if "reverse" in args and "--list" in args:
                    return 0, ""
                return 0, ""

        with tempfile.TemporaryDirectory() as td:
            trust_path = Path(td) / "trusted_usb.json"
            bridge = FakeAdb(["A", "B"], trust_path=trust_path, require_trust=True, auto_trust_initial=True)
            connected = asyncio.run(bridge.sync_once())
            self.assertEqual(sorted(connected), ["A", "B"])
            self.assertEqual(bridge.pending_trust, [])
            self.assertTrue(trust_path.is_file())

            bridge.devices = ["A", "C"]
            connected = asyncio.run(bridge.sync_once())
            self.assertEqual(connected, ["A"])
            self.assertEqual(bridge.pending_trust, ["C"])
            bridge.trust_serial("C")
            connected = asyncio.run(bridge.sync_once())
            self.assertEqual(sorted(connected), ["A", "C"])
            self.assertEqual(bridge.pending_trust, [])


if __name__ == "__main__":
    unittest.main()
