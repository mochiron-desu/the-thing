from __future__ import annotations

import asyncio
import logging
import time
from typing import Optional

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot

log = logging.getLogger("the_thing.connectivity")


class ConnectivityWatcher:
    """Tracks Wi-Fi, Ethernet, VPN, and internet reachability via NetworkManager D-Bus + async TCP latency."""

    def __init__(
        self,
        bus: EventBus,
        health: Optional[CollectorHealth] = None,
        expose_ssid: bool = True,
        ping_host: str = "1.1.1.1",
        ping_port: int = 443,
        ping_interval_sec: float = 15.0,
    ) -> None:
        self.bus = bus
        self.health = health
        self.expose_ssid = expose_ssid
        self.ping_host = ping_host
        self.ping_port = ping_port
        self.ping_interval_sec = ping_interval_sec

        self.wifi_connected = False
        self.wifi_ssid: Optional[str] = None
        self.ethernet_connected = False
        self.vpn_connected = False
        self.internet_ok = True
        self.captive_portal = False
        self.latency_ms: Optional[float] = None

        self._task: Optional[asyncio.Task[None]] = None
        self._ping_task: Optional[asyncio.Task[None]] = None
        self._sys_bus = None

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._nm_loop())
        if self._ping_task is None:
            self._ping_task = asyncio.create_task(self._latency_loop())

    async def stop(self) -> None:
        for t in (self._task, self._ping_task):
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

    def apply_to(self, snap: TelemetrySnapshot) -> None:
        snap.wifi_connected = self.wifi_connected
        snap.wifi_ssid = self.wifi_ssid if self.expose_ssid else None
        snap.ethernet_connected = self.ethernet_connected
        snap.vpn_connected = self.vpn_connected
        snap.internet_ok = self.internet_ok
        snap.captive_portal = self.captive_portal
        snap.latency_ms = self.latency_ms

    async def _latency_loop(self) -> None:
        while True:
            t0 = time.perf_counter()
            try:
                _, writer = await asyncio.wait_for(
                    asyncio.open_connection(self.ping_host, self.ping_port),
                    timeout=2.5,
                )
                ms = round((time.perf_counter() - t0) * 1000.0, 1)
                writer.close()
                try:
                    await writer.wait_closed()
                except Exception:
                    pass
                prev_ok = self.internet_ok
                self.latency_ms = ms
                self.internet_ok = True
                if not prev_ok:
                    self.bus.emit(NormalizedEvent("net.internet_restored", "connectivity", {"latency_ms": ms}, priority=55, ttl_sec=4.0))
            except asyncio.CancelledError:
                raise
            except Exception:
                prev_ok = self.internet_ok
                self.internet_ok = False
                self.latency_ms = None
                if prev_ok:
                    self.bus.emit(NormalizedEvent("net.internet_lost", "connectivity", {}, priority=70, ttl_sec=5.0))
            await asyncio.sleep(self.ping_interval_sec)

    async def _refresh_nm_state(self, nm_props, sys_bus) -> None:
        t0 = time.perf_counter()
        conn_state = int((await nm_props.call_get("org.freedesktop.NetworkManager", "Connectivity")).value)
        # NMConnectivityState: 4 = FULL, 2 = PORTAL, 3 = LIMITED, 1 = NONE
        self.captive_portal = (conn_state == 2)

        active_var = await nm_props.call_get("org.freedesktop.NetworkManager", "ActiveConnections")
        active_paths = active_var.value or []

        wifi = False
        eth = False
        vpn = False
        ssid: Optional[str] = None

        for path in active_paths:
            try:
                intro = await sys_bus.introspect("org.freedesktop.NetworkManager", path)
                obj = sys_bus.get_proxy_object("org.freedesktop.NetworkManager", path, intro)
                props = obj.get_interface("org.freedesktop.DBus.Properties")
                ctype = str((await props.call_get("org.freedesktop.NetworkManager.Connection.Active", "Type")).value)
                is_vpn = bool((await props.call_get("org.freedesktop.NetworkManager.Connection.Active", "Vpn")).value)
                cid = str((await props.call_get("org.freedesktop.NetworkManager.Connection.Active", "Id")).value)
                if is_vpn or ctype in ("vpn", "wireguard", "tun"):
                    vpn = True
                elif "wireless" in ctype or "wifi" in ctype:
                    wifi = True
                    ssid = cid
                elif "ethernet" in ctype:
                    eth = True
            except Exception:
                continue

        if vpn != self.vpn_connected:
            self.bus.emit(
                NormalizedEvent(
                    "net.vpn_connected" if vpn else "net.vpn_disconnected",
                    "connectivity",
                    {"vpn": vpn},
                    priority=60,
                    ttl_sec=4.5,
                )
            )
            if self.health:
                self.health.event_count += 1

        if wifi != self.wifi_connected:
            self.bus.emit(
                NormalizedEvent(
                    "net.wifi_connected" if wifi else "net.wifi_disconnected",
                    "connectivity",
                    {"ssid": ssid if self.expose_ssid else None},
                    priority=60,
                    ttl_sec=4.5,
                )
            )
            if self.health:
                self.health.event_count += 1

        self.wifi_connected = wifi
        self.wifi_ssid = ssid
        self.ethernet_connected = eth
        self.vpn_connected = vpn

        if self.health:
            self.health.record_ok(
                (time.perf_counter() - t0) * 1000.0,
                f"wifi={wifi} eth={eth} vpn={vpn} lat={self.latency_ms}ms",
            )

    async def _nm_loop(self) -> None:
        backoff = 2.0
        while True:
            try:
                from dbus_next.aio import MessageBus
                from dbus_next.constants import BusType

                self._sys_bus = await MessageBus(bus_type=BusType.SYSTEM).connect()
                intro = await self._sys_bus.introspect("org.freedesktop.NetworkManager", "/org/freedesktop/NetworkManager")
                obj = self._sys_bus.get_proxy_object("org.freedesktop.NetworkManager", "/org/freedesktop/NetworkManager", intro)
                nm_props = obj.get_interface("org.freedesktop.DBus.Properties")

                await self._refresh_nm_state(nm_props, self._sys_bus)

                refresh_scheduled = False

                def on_props_changed(iface, changed, invalidated) -> None:
                    nonlocal refresh_scheduled
                    if not refresh_scheduled and any(k in changed for k in ("ActiveConnections", "Connectivity", "State")):
                        refresh_scheduled = True

                        async def _do() -> None:
                            nonlocal refresh_scheduled
                            try:
                                await asyncio.sleep(0.25)
                                await self._refresh_nm_state(nm_props, self._sys_bus)
                            finally:
                                refresh_scheduled = False

                        asyncio.create_task(_do())

                nm_props.on_properties_changed(on_props_changed)
                backoff = 2.0
                await self._sys_bus.wait_for_disconnect()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if self.health:
                    self.health.record_error(str(exc))
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2.0)
