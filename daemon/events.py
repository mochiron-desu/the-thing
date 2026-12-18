from __future__ import annotations

import asyncio
import shutil
import time
import uuid
from collections import deque
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Deque, Dict, List, Optional

SCHEMA_VERSION = "2.0"


@dataclass
class NormalizedEvent:
    type: str
    source: str
    data: Dict[str, Any] = field(default_factory=dict)
    priority: int = 50
    ttl_sec: float = 6.0
    correlation_id: Optional[str] = None
    id: str = field(default_factory=lambda: uuid.uuid4().hex[:12])
    ts: float = field(default_factory=time.time)
    schema: str = SCHEMA_VERSION

    @property
    def expires_at(self) -> float:
        return self.ts + self.ttl_sec

    def is_expired(self, now: Optional[float] = None) -> bool:
        return (now or time.time()) >= self.expires_at

    def to_dict(self) -> Dict[str, Any]:
        return {
            "schema": self.schema,
            "id": self.id,
            "type": self.type,
            "source": self.source,
            "ts": round(self.ts, 3),
            "priority": self.priority,
            "ttl_sec": self.ttl_sec,
            "correlation_id": self.correlation_id,
            "data": self.data,
        }


@dataclass
class CollectorHealth:
    name: str
    enabled: bool = True
    available: bool = True
    last_ok_ts: float = 0.0
    last_error: Optional[str] = None
    error_count: int = 0
    event_count: int = 0
    last_latency_ms: float = 0.0
    avg_latency_ms: float = 0.0
    latest_summary: Optional[str] = None

    def record_ok(self, latency_ms: float, summary: Optional[str] = None) -> None:
        self.last_ok_ts = time.time()
        self.last_latency_ms = round(latency_ms, 2)
        if self.avg_latency_ms == 0.0:
            self.avg_latency_ms = self.last_latency_ms
        else:
            self.avg_latency_ms = round(self.avg_latency_ms * 0.8 + self.last_latency_ms * 0.2, 2)
        if summary is not None:
            self.latest_summary = summary

    def record_error(self, err: str) -> None:
        self.error_count += 1
        self.last_error = err[:200]

    def to_dict(self) -> Dict[str, Any]:
        return {
            "name": self.name,
            "enabled": self.enabled,
            "available": self.available,
            "last_ok_ts": round(self.last_ok_ts, 2),
            "last_error": self.last_error,
            "error_count": self.error_count,
            "event_count": self.event_count,
            "last_latency_ms": self.last_latency_ms,
            "avg_latency_ms": self.avg_latency_ms,
            "latest_summary": self.latest_summary,
        }


class EventBus:
    """Bounded event ring buffer with priority-aware temporary reaction lookup."""

    def __init__(self, maxlen: int = 128) -> None:
        self.events: Deque[NormalizedEvent] = deque(maxlen=maxlen)
        self._listeners: List[Callable[[NormalizedEvent], None]] = []
        self._dedup_ts: Dict[str, float] = {}

    def subscribe(self, cb: Callable[[NormalizedEvent], None]) -> None:
        self._listeners.append(cb)

    def emit(self, event: NormalizedEvent, dedup_window_sec: float = 0.0) -> bool:
        now = time.time()
        if dedup_window_sec > 0.0:
            key = f"{event.source}:{event.type}:{event.correlation_id or ''}"
            prev = self._dedup_ts.get(key, 0.0)
            if (now - prev) < dedup_window_sec:
                return False
            self._dedup_ts[key] = now
            if len(self._dedup_ts) > 256:
                cutoff = now - 60.0
                self._dedup_ts = {k: v for k, v in self._dedup_ts.items() if v >= cutoff}

        self.events.append(event)
        for cb in self._listeners:
            try:
                cb(event)
            except Exception:
                pass
        return True

    def active_reaction(self, now: Optional[float] = None) -> Optional[NormalizedEvent]:
        ts = now or time.time()
        best: Optional[NormalizedEvent] = None
        for ev in reversed(self.events):
            if ev.ttl_sec <= 0 or ev.is_expired(ts):
                continue
            if best is None or ev.priority > best.priority:
                best = ev
        return best

    def recent(self, limit: int = 20) -> List[Dict[str, Any]]:
        items = list(self.events)[-limit:]
        return [e.to_dict() for e in reversed(items)]


class CapabilityRegistry:
    """Probes host hardware, kernel interfaces, D-Bus services, and CLI tools at startup."""

    def __init__(self) -> None:
        self.capabilities: Dict[str, bool] = {}
        self.meta: Dict[str, Any] = {}
        self.health: Dict[str, CollectorHealth] = {}

    def register_collector(self, name: str, enabled: bool = True, available: bool = True) -> CollectorHealth:
        h = CollectorHealth(name=name, enabled=enabled, available=available)
        self.health[name] = h
        return h

    async def probe(self) -> Dict[str, bool]:
        import os

        self.capabilities["psi"] = all(
            Path(f"/proc/pressure/{k}").is_file() for k in ("cpu", "io", "memory")
        )
        hwmon_temps = list(Path("/sys/class/hwmon").glob("hwmon*/temp*_input"))
        hwmon_fans = list(Path("/sys/class/hwmon").glob("hwmon*/fan*_input"))
        self.capabilities["thermal_hwmon"] = len(hwmon_temps) > 0
        self.capabilities["fan_rpm"] = len(hwmon_fans) > 0
        self.capabilities["battery_sysfs"] = any(
            (p / "type").is_file() and (p / "type").read_text(errors="ignore").strip() == "Battery"
            for p in Path("/sys/class/power_supply").glob("*")
        )
        self.capabilities["wayland"] = os.environ.get("XDG_SESSION_TYPE", "").lower() == "wayland"
        self.capabilities["adb"] = shutil.which("adb") is not None
        self.capabilities["pactl"] = shutil.which("pactl") is not None
        self.capabilities["udevadm"] = shutil.which("udevadm") is not None
        self.capabilities["git"] = shutil.which("git") is not None

        # Check system & session D-Bus well-known names once
        try:
            from dbus_next.aio import MessageBus
            from dbus_next.constants import BusType

            sys_bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
            intro = await sys_bus.introspect("org.freedesktop.DBus", "/org/freedesktop/DBus")
            iface = sys_bus.get_proxy_object("org.freedesktop.DBus", "/org/freedesktop/DBus", intro).get_interface("org.freedesktop.DBus")
            sys_names = set(await iface.call_list_names())
            sys_bus.disconnect()

            self.capabilities["upower"] = "org.freedesktop.UPower" in sys_names
            self.capabilities["networkmanager"] = "org.freedesktop.NetworkManager" in sys_names
            self.capabilities["bluez"] = "org.bluez" in sys_names
            self.capabilities["logind"] = "org.freedesktop.login1" in sys_names
            self.capabilities["udisks2"] = "org.freedesktop.UDisks2" in sys_names
        except Exception:
            for k in ("upower", "networkmanager", "bluez", "logind", "udisks2"):
                self.capabilities[k] = False

        try:
            from dbus_next.aio import MessageBus
            from dbus_next.constants import BusType

            ses_bus = await MessageBus(bus_type=BusType.SESSION).connect()
            intro = await ses_bus.introspect("org.freedesktop.DBus", "/org/freedesktop/DBus")
            iface = ses_bus.get_proxy_object("org.freedesktop.DBus", "/org/freedesktop/DBus", intro).get_interface("org.freedesktop.DBus")
            ses_names = set(await iface.call_list_names())
            ses_bus.disconnect()

            self.capabilities["gnome_shell"] = "org.gnome.Shell" in ses_names
            self.capabilities["gnome_screensaver"] = "org.gnome.ScreenSaver" in ses_names
            self.capabilities["gnome_idle_monitor"] = "org.gnome.Mutter.IdleMonitor" in ses_names
            self.capabilities["notifications_dbus"] = "org.freedesktop.Notifications" in ses_names
            self.capabilities["thething_gnome_ext"] = "org.thething.GnomeBridge" in ses_names
        except Exception:
            for k in ("gnome_shell", "gnome_screensaver", "gnome_idle_monitor", "notifications_dbus", "thething_gnome_ext"):
                self.capabilities[k] = False

        return dict(self.capabilities)

    def diagnostics(self) -> Dict[str, Any]:
        return {
            "capabilities": self.capabilities,
            "collectors": {k: v.to_dict() for k, v in self.health.items()},
        }
