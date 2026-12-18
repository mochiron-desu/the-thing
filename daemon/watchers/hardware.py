from __future__ import annotations

import asyncio
import logging
import time
from pathlib import Path
from typing import Callable, Dict, List, Optional

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot

log = logging.getLogger("the_thing.hardware")


class HardwareWatcher:
    """Event-driven USB/DRM monitor via `udevadm monitor` + BlueZ D-Bus device tracking."""

    def __init__(
        self,
        bus: EventBus,
        health: Optional[CollectorHealth] = None,
        on_usb_change: Optional[Callable[[], None]] = None,
    ) -> None:
        self.bus = bus
        self.health = health
        self.on_usb_change = on_usb_change

        self.usb_devices = 0
        self.external_monitors = 0
        self.bt_devices: List[str] = []
        self.bt_audio_connected = False

        self._udev_task: Optional[asyncio.Task[None]] = None
        self._bt_task: Optional[asyncio.Task[None]] = None
        self._udev_proc: Optional[asyncio.subprocess.Process] = None
        self._sys_bus = None

    def start(self) -> None:
        self._scan_drm()
        if self._udev_task is None:
            self._udev_task = asyncio.create_task(self._udev_loop())
        if self._bt_task is None:
            self._bt_task = asyncio.create_task(self._bluez_loop())

    async def stop(self) -> None:
        if self._udev_proc and self._udev_proc.returncode is None:
            self._udev_proc.terminate()
        for t in (self._udev_task, self._bt_task):
            if t:
                t.cancel()
                try:
                    await t
                except asyncio.CancelledError:
                    pass
        if self._sys_bus is not None:
            try:
                self._sys_bus.disconnect()
            except Exception:
                pass

    def _scan_drm(self) -> None:
        ext = 0
        for status_file in Path("/sys/class/drm").glob("card*-*/status"):
            try:
                name = status_file.parent.name
                if "eDP" in name or "LVDS" in name:
                    continue
                if status_file.read_text(errors="ignore").strip() == "connected":
                    ext += 1
            except Exception:
                pass
        self.external_monitors = ext

    def apply_to(self, snap: TelemetrySnapshot) -> None:
        snap.usb_devices = self.usb_devices
        snap.external_monitors = self.external_monitors
        snap.bt_devices = list(self.bt_devices)
        snap.bt_audio_connected = self.bt_audio_connected

    async def _udev_loop(self) -> None:
        backoff = 2.0
        while True:
            try:
                self._udev_proc = await asyncio.create_subprocess_exec(
                    "udevadm",
                    "monitor",
                    "--udev",
                    "--subsystem-match=usb",
                    "--subsystem-match=drm",
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                assert self._udev_proc.stdout is not None
                backoff = 2.0
                if self.health:
                    self.health.record_ok(0.1, f"ext_mon={self.external_monitors} bt={len(self.bt_devices)}")

                while True:
                    raw = await self._udev_proc.stdout.readline()
                    if not raw:
                        break
                    line = raw.decode("utf-8", errors="replace").strip()
                    if not line.startswith("UDEV "):
                        continue
                    # Example: UDEV [123.45] add /devices/... (usb)
                    parts = line.split()
                    if len(parts) < 4:
                        continue
                    action = parts[2]
                    subsys = parts[-1].strip("()")
                    if subsys == "usb" and action in ("add", "remove"):
                        if action == "add":
                            self.usb_devices += 1
                        else:
                            self.usb_devices = max(0, self.usb_devices - 1)
                        self.bus.emit(
                            NormalizedEvent(
                                f"usb.{action}",
                                "udev",
                                {"action": action},
                                priority=62,
                                ttl_sec=4.5,
                            ),
                            dedup_window_sec=1.0,
                        )
                        if self.health:
                            self.health.event_count += 1
                        if self.on_usb_change:
                            self.on_usb_change()
                    elif subsys == "drm" and action == "change":
                        prev = self.external_monitors
                        self._scan_drm()
                        if self.external_monitors != prev:
                            self.bus.emit(
                                NormalizedEvent(
                                    "display.monitor_changed",
                                    "udev",
                                    {"external_monitors": self.external_monitors},
                                    priority=58,
                                    ttl_sec=4.5,
                                )
                            )
                await self._udev_proc.wait()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if self.health:
                    self.health.record_error(str(exc))
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2.0)

    async def _refresh_bluez(self, obj_mgr) -> None:
        t0 = time.perf_counter()
        managed = await obj_mgr.call_get_managed_objects()
        connected_names: List[str] = []
        audio_connected = False

        for _path, ifaces in managed.items():
            dev = ifaces.get("org.bluez.Device1")
            if not dev:
                continue
            is_conn = bool(dev.get("Connected").value) if "Connected" in dev else False
            if not is_conn:
                continue
            name = str(dev.get("Alias").value) if "Alias" in dev else "Bluetooth Device"
            connected_names.append(name)
            icon = str(dev.get("Icon").value) if "Icon" in dev else ""
            uuids = dev.get("UUIDs").value if "UUIDs" in dev else []
            if "audio" in icon or any(str(u).startswith(("0000110b", "0000111e", "0000110a")) for u in uuids):
                audio_connected = True

        self.bt_devices = connected_names
        self.bt_audio_connected = audio_connected
        if self.health:
            self.health.record_ok(
                (time.perf_counter() - t0) * 1000.0,
                f"ext_mon={self.external_monitors} bt={len(connected_names)}",
            )

    async def _bluez_loop(self) -> None:
        backoff = 2.0
        while True:
            try:
                from dbus_next.aio import MessageBus
                from dbus_next.constants import BusType

                self._sys_bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
                intro = await self._sys_bus.introspect("org.bluez", "/")
                obj = self._sys_bus.get_proxy_object("org.bluez", "/", intro)
                obj_mgr = obj.get_interface("org.freedesktop.DBus.ObjectManager")

                await self._refresh_bluez(obj_mgr)

                def _on_iface_added(_path, _ifaces) -> None:
                    asyncio.create_task(self._on_bt_signal(obj_mgr))

                def _on_iface_removed(_path, _ifaces) -> None:
                    asyncio.create_task(self._on_bt_signal(obj_mgr))

                obj_mgr.on_interfaces_added(_on_iface_added)
                obj_mgr.on_interfaces_removed(_on_iface_removed)
                backoff = 2.0
                await self._sys_bus.wait_for_disconnect()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if self.health:
                    self.health.record_error(str(exc))
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2.0)

    async def _on_bt_signal(self, obj_mgr) -> None:
        prev = set(self.bt_devices)
        prev_audio = self.bt_audio_connected
        await self._refresh_bluez(obj_mgr)
        cur = set(self.bt_devices)
        for added in cur - prev:
            self.bus.emit(NormalizedEvent("bt.connected", "bluez", {"device": added, "audio": self.bt_audio_connected}, priority=60, ttl_sec=4.5))
            if self.health:
                self.health.event_count += 1
        for removed in prev - cur:
            self.bus.emit(NormalizedEvent("bt.disconnected", "bluez", {"device": removed}, priority=55, ttl_sec=4.0))
            if self.health:
                self.health.event_count += 1
        if self.bt_audio_connected != prev_audio:
            self.bus.emit(NormalizedEvent("bt.audio_changed", "bluez", {"audio": self.bt_audio_connected}, priority=58, ttl_sec=4.0))
