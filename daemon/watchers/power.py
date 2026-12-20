from __future__ import annotations

import asyncio
import logging
import os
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
        self.session_locked: bool = False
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

    def _set_session_locked(self, locked: bool) -> None:
        val = bool(locked)
        if val != self.session_locked:
            self.session_locked = val
            self.bus.emit(
                NormalizedEvent(
                    type="logind.session_locked" if val else "logind.session_unlocked",
                    source="logind",
                    priority=75,
                    ttl_sec=4.0,
                    data={"locked": val},
                )
            )
            if self.health:
                self.health.event_count += 1

    async def _dbus_loop(self) -> None:
        backoff = 2.0
        uid = os.getuid()
        while True:
            try:
                from dbus_next.aio import MessageBus
                from dbus_next.constants import BusType

                self._sys_bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
                mgr = None
                watched_session_path: Optional[str] = None
                watched_session_iface = None

                # Subscribe to logind PrepareForSleep / PrepareForShutdown + graphical Session Lock/Unlock/LockedHint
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

                async def sync_logind_session() -> None:
                    nonlocal watched_session_path, watched_session_iface
                    if self._sys_bus is None or mgr is None:
                        return
                    try:
                        if watched_session_iface is not None:
                            locked_hint = bool(await watched_session_iface.get_locked_hint())
                            self._set_session_locked(locked_hint)
                            return

                        sessions = await mgr.call_list_sessions()
                        chosen_path: Optional[str] = None
                        for _sid, s_uid, _user, seat, s_path in sessions:
                            if int(s_uid) == uid and seat:
                                chosen_path = str(s_path)
                                break
                        if not chosen_path:
                            return

                        s_intro = await self._sys_bus.introspect("org.freedesktop.login1", chosen_path)
                        s_obj = self._sys_bus.get_proxy_object("org.freedesktop.login1", chosen_path, s_intro)
                        s_iface = s_obj.get_interface("org.freedesktop.login1.Session")
                        s_iface.on_lock(lambda: self._set_session_locked(True))
                        s_iface.on_unlock(lambda: self._set_session_locked(False))
                        try:
                            props_iface = s_obj.get_interface("org.freedesktop.DBus.Properties")

                            def on_props_changed(iface_name: str, changed: dict, _invalidated: list) -> None:
                                if iface_name == "org.freedesktop.login1.Session" and "LockedHint" in changed:
                                    variant = changed["LockedHint"]
                                    raw_val = getattr(variant, "value", variant)
                                    self._set_session_locked(bool(raw_val))

                            props_iface.on_properties_changed(on_props_changed)
                        except Exception:
                            pass

                        watched_session_path = chosen_path
                        watched_session_iface = s_iface
                        self._set_session_locked(bool(await s_iface.get_locked_hint()))
                        log.info("Attached to logind session %s (locked=%s)", watched_session_path, self.session_locked)
                    except Exception as exc:
                        log.debug("logind session sync failed, will retry: %s", exc)
                        watched_session_path = None
                        watched_session_iface = None

                await sync_logind_session()

                backoff = 2.0
                disconnect_task = asyncio.create_task(self._sys_bus.wait_for_disconnect())
                try:
                    while not disconnect_task.done():
                        done, _ = await asyncio.wait({disconnect_task}, timeout=3.0)
                        if done:
                            break
                        await sync_logind_session()
                finally:
                    if not disconnect_task.done():
                        disconnect_task.cancel()
                        try:
                            await disconnect_task
                        except asyncio.CancelledError:
                            pass
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if self.health:
                    self.health.record_error(str(exc))
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2.0)
