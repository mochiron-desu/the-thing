from __future__ import annotations

import asyncio
import time
import unittest
from pathlib import Path

from daemon.config import ConfigStore
from daemon.events import CapabilityRegistry, EventBus, NormalizedEvent
from daemon.state_engine import LayeredStateResolver
from daemon.telemetry import DerivedStateTracker, TelemetrySnapshot
from daemon.watchers.antigravity import AntigravityStatus
from daemon.watchers.media import MediaStatus
from daemon.watchers.notifications import NotificationEvent
from daemon.watchers.system_telemetry import SystemTelemetryCollector


class TestEventBusAndDerived(unittest.TestCase):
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


if __name__ == "__main__":
    unittest.main()
