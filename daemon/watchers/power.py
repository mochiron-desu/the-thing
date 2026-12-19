from __future__ import annotations

import asyncio
import logging
import time
from pathlib import Path
from typing import Optional

import psutil

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot

log = logging.getLogger("the_thing.power")


class PowerAndSessionWatcher:
    """Monitors battery/AC via UPower D-Bus (+ sysfs fallback) and suspend/shutdown via logind."""

    def __init__(self, bus: EventBus, health: Optional[CollectorHealth] = None) -> None:
        self.bus = bus
        self.health = health
        self._task: Optional[asyncio.Task[None]] = None
        self._sys_bus = None
        self._last_plugged: Optional[bool] = None
        self._last_full_notified = False
        self.system_suspending: bool = False
        self._battery_path = self._find_battery_sysfs()

    def apply_to(self, snap: TelemetrySnapshot) -> None:
        snap.system_suspending = self.system_suspending

    @staticmethod
    def _find_battery_sysfs() -> Optional[Path]:
        for p in sorted(Path("/sys/class/power_supply").glob("*")):
            t = p / "type"
            if t.is_file() and t.read_text(errors="ignore").strip() == "Battery":
                if (p / "capacity").is_file():
                    return p
        return None

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._dbus_loop())

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
        if self._sys_bus is not None:
            try:
                self._sys_bus.disconnect()
            except Exception:
                pass

    def poll_sysfs(self, snap: TelemetrySnapshot) -> None:
        t0 = time.perf_counter()
        batt = psutil.sensors_battery()
        if batt is not None:
            pct = int(round(batt.percent))
            plugged = bool(batt.power_plugged)
            snap.battery_percent = pct
            snap.battery_plugged = plugged
            if plugged and pct >= 99:
                snap.battery_state = "full"
            elif plugged:
                snap.battery_state = "charging"
            else:
                snap.battery_state = "discharging"

            if not plugged and pct <= 10:
                snap.battery_warning = "critical"
            elif not plugged and pct <= 20:
                snap.battery_warning = "low"
            else:
                snap.battery_warning = "none"

            if not plugged and batt.secsleft not in (psutil.POWER_TIME_UNKNOWN, psutil.POWER_TIME_UNLIMITED) and batt.secsleft > 0:
                snap.time_to_empty_min = int(batt.secsleft // 60)
            else:
                snap.time_to_empty_min = None

            self._emit_transitions(pct, plugged)

        # Read energy rate (power_now in uW) directly from sysfs if present
        if self._battery_path:
            p_now = self._battery_path / "power_now"
            if p_now.is_file():
                try:
                    uw = int(p_now.read_text().strip())
                    snap.energy_rate_w = round(uw / 1_000_000.0, 2)
                except Exception:
                    pass

        if self.health:
            self.health.record_ok(
                (time.perf_counter() - t0) * 1000.0,
                f"batt={snap.battery_percent}% ({snap.battery_state})",
            )

    def _emit_transitions(self, pct: int, plugged: bool) -> None:
        if self._last_plugged is not None and self._last_plugged != plugged:
            ev_type = "power.charging_started" if plugged else "power.discharging"
            self.bus.emit(
                NormalizedEvent(
                    type=ev_type,
                    source="power",
                    priority=60,
                    ttl_sec=4.5,
                    data={"battery_percent": pct, "plugged": plugged},
                )
            )
            if self.health:
                self.health.event_count += 1
        self._last_plugged = plugged

        if plugged and pct >= 99 and not self._last_full_notified:
            self._last_full_notified = True
            self.bus.emit(
                NormalizedEvent(
                    type="power.full",
                    source="power",
                    priority=55,
                    ttl_sec=5.0,
                    data={"battery_percent": pct},
                )
            )
        elif pct < 95:
            self._last_full_notified = False

    async def _dbus_loop(self) -> None:
        backoff = 2.0
        while True:
            try:
                from dbus_next.aio import MessageBus
                from dbus_next.constants import BusType

                self._sys_bus = await MessageBus(bus_type=BusType.SYSTEM).connect()

                # Subscribe to logind PrepareForSleep / PrepareForShutdown
                try:
                    intro = await self._sys_bus.introspect("org.freedesktop.login1", "/org/freedesktop/login1")
                    obj = self._sys_bus.get_proxy_object("org.freedesktop.login1", "/org/freedesktop/login1", intro)
                    mgr = obj.get_interface("org.freedesktop.login1.Manager")

                    def on_sleep(start: bool) -> None:
                        self.system_suspending = bool(start)
                        ev_type = "system.suspend" if start else "system.resume"
                        self.bus.emit(
                            NormalizedEvent(
                                type=ev_type,
                                source="logind",
                                priority=85,
                                ttl_sec=4.0,
                                data={"suspending": bool(start)},
                            )
                        )
                        if self.health:
                            self.health.event_count += 1

                    def on_shutdown(start: bool) -> None:
                        if start:
                            self.bus.emit(
                                NormalizedEvent(
                                    type="system.shutdown",
                                    source="logind",
                                    priority=95,
                                    ttl_sec=5.0,
                                    data={},
                                )
                            )

                    mgr.on_prepare_for_sleep(on_sleep)
                    mgr.on_prepare_for_shutdown(on_shutdown)
                except Exception as exc:
                    log.debug("logind signal setup skipped: %s", exc)

                backoff = 2.0
                await self._sys_bus.wait_for_disconnect()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if self.health:
                    self.health.record_error(str(exc))
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2.0)
