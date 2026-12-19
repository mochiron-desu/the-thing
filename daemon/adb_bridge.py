from __future__ import annotations

import asyncio
import logging
from typing import Optional, Set

from daemon.events import EventBus, NormalizedEvent

log = logging.getLogger("the_thing.adb")

ANDROID_COMPONENT = "com.thething.app/.MainActivity"


class AdbBridge:
    """Maintains `adb reverse tcp:<port> tcp:<port>` and auto-launches the app on USB attach."""

    def __init__(self, port: int, auto_launch: bool = True, bus: Optional[EventBus] = None) -> None:
        self.port = port
        self.auto_launch = auto_launch
        self.bus = bus
        self._reversed_serials: Set[str] = set()
        self._known_serials: Set[str] = set()
        self.connected_devices: list[str] = []
        self._lock = asyncio.Lock()

    async def _has_reverse_rule(self, serial: str, spec: str) -> bool:
        rc, out = await self._run_adb("-s", serial, "reverse", "--list")
        if rc != 0:
            return False
        return any(spec in line.split() for line in out.splitlines())

    async def _run_adb(self, *args: str) -> tuple[int, str]:
        try:
            proc = await asyncio.create_subprocess_exec(
                "adb",
                *args,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.STDOUT,
            )
            out, _ = await asyncio.wait_for(proc.communicate(), timeout=5.0)
            return proc.returncode or 0, out.decode("utf-8", errors="replace").strip()
        except FileNotFoundError:
            return 127, "adb not found"
        except Exception as exc:
            return 1, str(exc)

    async def sync_once(self) -> list[str]:
        async with self._lock:
            rc, out = await self._run_adb("devices")
            if rc != 0:
                self.connected_devices = []
                self._reversed_serials.clear()
                return []

            active: list[str] = []
            unauthorized: list[str] = []
            for line in out.splitlines()[1:]:
                parts = line.split()
                if len(parts) >= 2:
                    if parts[1] == "device":
                        active.append(parts[0])
                    elif parts[1] == "unauthorized":
                        unauthorized.append(parts[0])

            if unauthorized and self.bus:
                self.bus.emit(
                    NormalizedEvent("adb.unauthorized", "adb", {"serials": unauthorized}, priority=66, ttl_sec=6.0),
                    dedup_window_sec=10.0,
                )

            prev_set = set(self.connected_devices)
            cur_set = set(active)
            for gone in prev_set - cur_set:
                if self.bus:
                    self.bus.emit(NormalizedEvent("adb.disconnected", "adb", {"serial": gone}, priority=55, ttl_sec=4.0))

            self._reversed_serials &= cur_set
            spec = f"tcp:{self.port}"

            for serial in active:
                is_new_device = serial not in self._known_serials
                has_reverse = await self._has_reverse_rule(serial, spec)
                if not has_reverse:
                    rrc, rout = await self._run_adb("-s", serial, "reverse", spec, spec)
                    if rrc == 0:
                        if is_new_device:
                            log.info("ADB reverse active for %s on port %d", serial, self.port)
                        else:
                            log.info("ADB reverse restored for %s on port %d", serial, self.port)
                        self._reversed_serials.add(serial)
                        if is_new_device:
                            if self.bus:
                                self.bus.emit(NormalizedEvent("adb.connected", "adb", {"serial": serial}, priority=66, ttl_sec=4.5))
                            if self.auto_launch:
                                lrc, lout = await self._run_adb(
                                    "-s", serial, "shell", "am", "start", "-n", ANDROID_COMPONENT
                                )
                                if lrc == 0:
                                    log.info("Auto-launched The Thing on %s", serial)
                                else:
                                    log.warning("Auto-launch failed on %s: %s", serial, lout)
                    else:
                        self._reversed_serials.discard(serial)
                        log.warning("ADB reverse failed for %s: %s", serial, rout)
                else:
                    self._reversed_serials.add(serial)

            self._known_serials = cur_set
            self.connected_devices = active
            return active
