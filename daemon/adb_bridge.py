from __future__ import annotations

import asyncio
import json
import logging
import os
from pathlib import Path
from typing import Optional, Set

from daemon.events import EventBus, NormalizedEvent

log = logging.getLogger("the_thing.adb")

ANDROID_COMPONENT = "com.thething.app/.MainActivity"
DEFAULT_TRUST_PATH = Path("~/.config/the-thing/trusted_usb.json").expanduser()


class AdbBridge:
    """Maintains `adb reverse tcp:<port> tcp:<port>` and auto-launches the app on USB attach.

    When `require_trust` is on, only USB serials in the trust file get a reverse tunnel and
    auto-launch. A brand-new phone waits as `pending_trust` until `trust_serial` is called
    (for example by `scripts/adb_trust.py`). The first run migrates existing devices so the
    current phone keeps working.
    """

    def __init__(
        self,
        port: int,
        auto_launch: bool = True,
        bus: Optional[EventBus] = None,
        trust_path: Optional[Path] = None,
        require_trust: bool = False,
        auto_trust_initial: bool = True,
    ) -> None:
        self.port = port
        self.auto_launch = auto_launch
        self.bus = bus
        self._reversed_serials: Set[str] = set()
        self._known_serials: Set[str] = set()
        self.connected_devices: list[str] = []
        self.pending_trust: list[str] = []
        self.trust_path = Path(trust_path).expanduser() if trust_path is not None else None
        self.require_trust = bool(require_trust)
        self.auto_trust_initial = bool(auto_trust_initial)
        self.trusted_serials: Set[str] = set()
        self.ignored_serials: Set[str] = set()
        self._trust_initialized = False
        self._lock = asyncio.Lock()

    # ----- USB trust file -----

    def _trust_file(self) -> Optional[Path]:
        return self.trust_path if self.require_trust else None

    def load_trust(self) -> None:
        path = self._trust_file()
        self.trusted_serials = set()
        self.ignored_serials = set()
        if path is None:
            self._trust_initialized = True
            return
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                self.trusted_serials = {str(s) for s in raw.get("trusted", []) if s}
                self.ignored_serials = {str(s) for s in raw.get("ignored", []) if s}
                self._trust_initialized = True
        except FileNotFoundError:
            self._trust_initialized = False
        except Exception as exc:
            log.warning("Could not read USB trust file %s: %s", path, exc)
            self._trust_initialized = False

    def save_trust(self) -> None:
        path = self._trust_file()
        if path is None:
            return
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp = path.with_name(path.name + ".tmp")
            tmp.write_text(
                json.dumps({"trusted": sorted(self.trusted_serials), "ignored": sorted(self.ignored_serials)}, indent=2)
                + "\n",
                encoding="utf-8",
            )
            os.chmod(tmp, 0o600)
            os.replace(tmp, path)
        except Exception as exc:
            log.warning("Could not write USB trust file %s: %s", path, exc)

    def trust_serial(self, serial: str) -> bool:
        serial = serial.strip()
        if not serial:
            return False
        if serial not in self.trusted_serials:
            log.info("Trusting USB device %s", serial)
        self.trusted_serials.add(serial)
        self.ignored_serials.discard(serial)
        self.pending_trust = [s for s in self.pending_trust if s != serial]
        self._trust_initialized = True
        self.save_trust()
        return True

    def ignore_serial(self, serial: str) -> bool:
        serial = serial.strip()
        if not serial:
            return False
        self.ignored_serials.add(serial)
        self.trusted_serials.discard(serial)
        self.pending_trust = [s for s in self.pending_trust if s != serial]
        self._trust_initialized = True
        self.save_trust()
        return True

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

            if self.require_trust:
                self.load_trust()
                if not self._trust_initialized and self.auto_trust_initial:
                    # First run with trust on: adopt the phones already plugged in.
                    self.trusted_serials = set(active) - self.ignored_serials
                    self._trust_initialized = True
                    self.save_trust()
                    log.info("Trusted existing USB device(s) on first run: %s", sorted(self.trusted_serials))
                pending = sorted(s for s in active if s not in self.trusted_serials and s not in self.ignored_serials)
                self.pending_trust = pending
                if pending and self.bus:
                    self.bus.emit(
                        NormalizedEvent("adb.trust_required", "adb", {"serials": pending}, priority=68, ttl_sec=6.0),
                        dedup_window_sec=10.0,
                    )
                active = [s for s in active if s in self.trusted_serials]
                cur_set = set(active)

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
