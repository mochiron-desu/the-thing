from __future__ import annotations

import asyncio
import logging
import time
from typing import Optional

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot

log = logging.getLogger("the_thing.gnome")


class GnomeWatcher:
    """
    Event-driven GNOME Wayland session watcher over D-Bus:
    1. Subscribes to `org.thething.GnomeBridge` if the GNOME Shell extension is active.
    2. Always subscribes to `org.gnome.ScreenSaver.ActiveChanged` and `org.gnome.Mutter.IdleMonitor`
       natively over `dbus-next` (zero `gdbus` subprocesses!).
    """

    def __init__(self, bus: EventBus, health: Optional[CollectorHealth] = None, idle_timeout_ms: int = 120000) -> None:
        self.bus = bus
        self.health = health
        self.idle_timeout_ms = idle_timeout_ms

        self.extension_connected = False
        self.active_app: Optional[str] = None
        self.window_category: str = "other"
        self.workspace_idx: int = 0
        self.fullscreen: bool = False
        self.screen_locked: bool = False
        self.user_idle: bool = False

        self._task: Optional[asyncio.Task[None]] = None
        self._ses_bus = None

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
        if self._ses_bus is not None:
            try:
                self._ses_bus.disconnect()
            except Exception:
                pass

    def apply_to(self, snap: TelemetrySnapshot) -> None:
        snap.active_app = self.active_app
        snap.window_category = self.window_category
        snap.workspace_idx = self.workspace_idx
        snap.fullscreen = self.fullscreen
        snap.screen_locked = self.screen_locked
        snap.user_idle = self.user_idle

    def _update_bridge_state(
        self,
        app_id: str,
        category: str,
        ws_idx: int,
        fullscreen: bool,
        locked: bool,
        idle: bool,
    ) -> None:
        if ws_idx != self.workspace_idx:
            self.bus.emit(
                NormalizedEvent("gnome.workspace_changed", "gnome", {"workspace": ws_idx}, priority=45, ttl_sec=3.0)
            )
        if locked != self.screen_locked:
            self.bus.emit(
                NormalizedEvent("gnome.screen_locked" if locked else "gnome.screen_unlocked", "gnome", {"locked": locked}, priority=75, ttl_sec=4.0)
            )
        if idle != self.user_idle:
            self.bus.emit(
                NormalizedEvent("gnome.user_idle" if idle else "gnome.user_active", "gnome", {"idle": idle}, priority=45, ttl_sec=3.5)
            )

        self.active_app = app_id or None
        self.window_category = category or "other"
        self.workspace_idx = int(ws_idx)
        self.fullscreen = bool(fullscreen)
        self.screen_locked = bool(locked)
        self.user_idle = bool(idle)
        if self.health:
            self.health.record_ok(0.2, f"cat={self.window_category} ws={self.workspace_idx} lock={self.screen_locked}")

    def _set_screen_locked(self, locked: bool) -> None:
        val = bool(locked)
        if val != self.screen_locked:
            self.screen_locked = val
            self.bus.emit(
                NormalizedEvent(
                    "gnome.screen_locked" if val else "gnome.screen_unlocked",
                    "gnome",
                    {"locked": val},
                    priority=75,
                    ttl_sec=4.0,
                )
            )
            if self.health:
                self.health.event_count += 1
                self.health.record_ok(0.3, f"ext={self.extension_connected} lock={self.screen_locked}")

    async def _dbus_loop(self) -> None:
        backoff = 2.0
        while True:
            try:
                from dbus_next.aio import MessageBus
                from dbus_next.constants import BusType

                self._ses_bus = await MessageBus(bus_type=BusType.SESSION).connect()
                ss_iface = None
                im_attached = False

                async def ensure_watchers() -> None:
                    nonlocal ss_iface, im_attached
                    if self._ses_bus is None:
                        return

                    # 1. Native ScreenSaver lock state & ActiveChanged signal (self-healing if GNOME Shell starts later)
                    if ss_iface is None:
                        try:
                            ss_intro = await self._ses_bus.introspect("org.gnome.ScreenSaver", "/org/gnome/ScreenSaver")
                            ss_obj = self._ses_bus.get_proxy_object("org.gnome.ScreenSaver", "/org/gnome/ScreenSaver", ss_intro)
                            iface = ss_obj.get_interface("org.gnome.ScreenSaver")
                            initial_lock = bool(await iface.call_get_active())
                            self._set_screen_locked(initial_lock)
                            iface.on_active_changed(self._set_screen_locked)
                            ss_iface = iface
                            log.info("Attached to org.gnome.ScreenSaver (locked=%s)", self.screen_locked)
                        except Exception as exc:
                            log.debug("ScreenSaver D-Bus not ready yet: %s", exc)
                    else:
                        try:
                            current_lock = bool(await ss_iface.call_get_active())
                            self._set_screen_locked(current_lock)
                        except Exception as exc:
                            log.debug("ScreenSaver poll failed, will re-attach: %s", exc)
                            ss_iface = None

                    # 2. Native Mutter IdleMonitor (retries until GNOME Shell exposes it)
                    if not im_attached:
                        try:
                            im_intro = await self._ses_bus.introspect("org.gnome.Mutter.IdleMonitor", "/org/gnome/Mutter/IdleMonitor/Core")
                            im_obj = self._ses_bus.get_proxy_object("org.gnome.Mutter.IdleMonitor", "/org/gnome/Mutter/IdleMonitor/Core", im_intro)
                            im_iface = im_obj.get_interface("org.gnome.Mutter.IdleMonitor")
                            idle_watch = await im_iface.call_add_idle_watch(self.idle_timeout_ms)
                            active_watch = await im_iface.call_add_user_active_watch()

                            def on_watch_fired(watch_id: int) -> None:
                                if watch_id == idle_watch:
                                    self.user_idle = True
                                    self.bus.emit(NormalizedEvent("gnome.user_idle", "gnome", {"idle": True}, priority=45, ttl_sec=3.5))
                                elif watch_id == active_watch:
                                    self.user_idle = False
                                    self.bus.emit(NormalizedEvent("gnome.user_active", "gnome", {"idle": False}, priority=45, ttl_sec=3.5))

                            im_iface.on_watch_fired(on_watch_fired)
                            im_attached = True
                        except Exception as exc:
                            log.debug("IdleMonitor D-Bus unavailable: %s", exc)

                    # 3. Optional The Thing GNOME Bridge extension
                    if not self.extension_connected:
                        try:
                            br_intro = await self._ses_bus.introspect("org.thething.GnomeBridge", "/org/thething/GnomeBridge")
                            br_obj = self._ses_bus.get_proxy_object("org.thething.GnomeBridge", "/org/thething/GnomeBridge", br_intro)
                            br_iface = br_obj.get_interface("org.thething.GnomeBridge")
                            state = await br_iface.call_get_state()
                            if isinstance(state, (list, tuple)) and len(state) >= 6:
                                self._update_bridge_state(*state[:6])
                            br_iface.on_state_changed(self._update_bridge_state)
                            self.extension_connected = True
                            log.info("Connected to org.thething.GnomeBridge extension")
                        except Exception:
                            self.extension_connected = False

                await ensure_watchers()
                if self.health:
                    self.health.record_ok(0.5, f"ext={self.extension_connected} lock={self.screen_locked}")

                backoff = 2.0
                disconnect_task = asyncio.create_task(self._ses_bus.wait_for_disconnect())
                try:
                    while not disconnect_task.done():
                        done, _ = await asyncio.wait({disconnect_task}, timeout=3.0)
                        if done:
                            break
                        await ensure_watchers()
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
