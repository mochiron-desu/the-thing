from __future__ import annotations

import glob
import time
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import psutil

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot


def _read_psi_some10(path: str) -> float:
    try:
        with open(path, "r", encoding="utf-8") as f:
            line = f.readline()
        for part in line.split():
            if part.startswith("avg10="):
                return float(part.split("=", 1)[1])
    except Exception:
        pass
    return 0.0


def _read_net_bytes() -> Tuple[int, int]:
    rx_total = 0
    tx_total = 0
    try:
        with open("/proc/net/dev", "r", encoding="utf-8") as f:
            lines = f.readlines()[2:]
        for line in lines:
            if ":" not in line:
                continue
            iface, rest = line.split(":", 1)
            iface = iface.strip()
            if iface == "lo" or iface.startswith("veth") or iface.startswith("br-"):
                continue
            fields = rest.split()
            if len(fields) >= 9:
                rx_total += int(fields[0])
                tx_total += int(fields[8])
    except Exception:
        pass
    return rx_total, tx_total


def _read_disk_sectors() -> Tuple[int, int]:
    read_sec = 0
    write_sec = 0
    try:
        with open("/proc/diskstats", "r", encoding="utf-8") as f:
            for line in f:
                parts = line.split()
                if len(parts) < 10:
                    continue
                dev = parts[2]
                # Count whole block devices only (nvme0n1, sda, mmcblk0) to avoid double counting partitions
                is_whole = (
                    (dev.startswith("nvme") and "p" not in dev.split("n", 1)[-1])
                    or (dev.startswith("sd") and dev[-1].isalpha())
                    or (dev.startswith("mmcblk") and "p" not in dev)
                    or (dev.startswith("vd") and dev[-1].isalpha())
                )
                if is_whole:
                    read_sec += int(parts[5])
                    write_sec += int(parts[9])
    except Exception:
        pass
    return read_sec, write_sec


def _read_vmstat_swap() -> Tuple[int, int]:
    pin = 0
    pout = 0
    try:
        with open("/proc/vmstat", "r", encoding="utf-8") as f:
            for line in f:
                if line.startswith("pswpin "):
                    pin = int(line.split()[1])
                elif line.startswith("pswpout "):
                    pout = int(line.split()[1])
                    break
    except Exception:
        pass
    return pin, pout


class SystemTelemetryCollector:
    """Zero-subprocess tiered collector for CPU, RAM, swap, PSI, disk, network, and thermals."""

    def __init__(self, bus: EventBus, health: Optional[CollectorHealth] = None) -> None:
        self.bus = bus
        self.health = health
        self._boot_time = psutil.boot_time()

        # Cached hwmon paths discovered once
        self._temp_paths: List[Path] = []
        self._fan_paths: List[Path] = []
        self._throttle_path = Path("/sys/devices/system/cpu/cpu0/thermal_throttle/package_throttle_count")
        self._discover_hwmon()

        # Delta state
        now = time.monotonic()
        self._last_net_ts = now
        self._last_net_bytes = _read_net_bytes()
        self._last_disk_ts = now
        self._last_disk_sectors = _read_disk_sectors()
        self._last_swap_ts = now
        self._last_swap_pages = _read_vmstat_swap()
        self._last_throttle_count = self._read_throttle_count()

        self._last_psi_ts = 0.0
        self._last_thermal_ts = 0.0

        # Prime psutil cpu_percent
        psutil.cpu_percent(percpu=True)

    def _discover_hwmon(self) -> None:
        preferred: List[Path] = []
        fallback: List[Path] = []
        for hw in sorted(Path("/sys/class/hwmon").glob("hwmon*")):
            name_file = hw / "name"
            name = name_file.read_text(errors="ignore").strip().lower() if name_file.is_file() else ""
            temps = sorted(hw.glob("temp*_input"))
            if any(k in name for k in ("coretemp", "k10temp", "zenpower", "tcpu")):
                preferred.extend(temps[:2])
            else:
                fallback.extend(temps[:1])
            self._fan_paths.extend(sorted(hw.glob("fan*_input")))
        self._temp_paths = preferred if preferred else fallback
        if not self._temp_paths:
            for tz in sorted(Path("/sys/class/thermal").glob("thermal_zone*")):
                tfile = tz / "type"
                if tfile.is_file() and "cpu" in tfile.read_text(errors="ignore").lower():
                    temp_f = tz / "temp"
                    if temp_f.is_file():
                        self._temp_paths.append(temp_f)

    def _read_throttle_count(self) -> int:
        try:
            if self._throttle_path.is_file():
                return int(self._throttle_path.read_text().strip())
        except Exception:
            pass
        return 0

    def sample(self, snap: TelemetrySnapshot, psi_interval: float = 2.0, thermal_interval: float = 3.0) -> None:
        t0 = time.perf_counter()
        now = time.monotonic()

        # 1. CPU, freq, RAM, swap (fast, every tick ~1s)
        per_core = psutil.cpu_percent(percpu=True)
        snap.cpu_per_core = [round(c, 1) for c in per_core]
        snap.cpu_percent = round(sum(per_core) / len(per_core), 1) if per_core else round(psutil.cpu_percent(), 1)

        freq = psutil.cpu_freq()
        snap.cpu_freq_mhz = round(freq.current, 0) if freq else None

        vm = psutil.virtual_memory()
        snap.ram_percent = round(vm.percent, 1)
        snap.ram_available_mb = int(vm.available // (1024 * 1024))

        sw = psutil.swap_memory()
        snap.swap_percent = round(sw.percent, 1)
        snap.uptime_sec = int(time.time() - self._boot_time)

        # Network throughput delta
        dt_net = now - self._last_net_ts
        if dt_net >= 0.8:
            rx, tx = _read_net_bytes()
            snap.net_rx_kbps = round(max(0, rx - self._last_net_bytes[0]) / 1024.0 / dt_net, 1)
            snap.net_tx_kbps = round(max(0, tx - self._last_net_bytes[1]) / 1024.0 / dt_net, 1)
            self._last_net_bytes = (rx, tx)
            self._last_net_ts = now

        # 2. PSI, Swap I/O, Disk throughput (every ~2s)
        if (now - self._last_psi_ts) >= psi_interval:
            self._last_psi_ts = now
            snap.psi_cpu_some10 = round(_read_psi_some10("/proc/pressure/cpu"), 2)
            snap.psi_io_some10 = round(_read_psi_some10("/proc/pressure/io"), 2)
            snap.psi_mem_some10 = round(_read_psi_some10("/proc/pressure/memory"), 2)

            dt_disk = now - self._last_disk_ts
            if dt_disk > 0.2:
                r_sec, w_sec = _read_disk_sectors()
                # Linux kernel reports 512-byte sectors in /proc/diskstats
                snap.disk_read_kbps = round(max(0, r_sec - self._last_disk_sectors[0]) * 0.5 / dt_disk, 1)
                snap.disk_write_kbps = round(max(0, w_sec - self._last_disk_sectors[1]) * 0.5 / dt_disk, 1)
                self._last_disk_sectors = (r_sec, w_sec)
                self._last_disk_ts = now

            dt_sw = now - self._last_swap_ts
            if dt_sw > 0.2:
                pin, pout = _read_vmstat_swap()
                # 4 KB per page
                snap.swap_in_kbps = round(max(0, pin - self._last_swap_pages[0]) * 4.0 / dt_sw, 1)
                snap.swap_out_kbps = round(max(0, pout - self._last_swap_pages[1]) * 4.0 / dt_sw, 1)
                self._last_swap_pages = (pin, pout)
                self._last_swap_ts = now

            try:
                snap.disk_percent = round(psutil.disk_usage("/").percent, 1)
            except Exception:
                pass

        # 3. Thermals & Fans (every ~3s)
        if (now - self._last_thermal_ts) >= thermal_interval:
            self._last_thermal_ts = now
            temps: List[float] = []
            for p in self._temp_paths:
                try:
                    val = int(p.read_text().strip()) / 1000.0
                    if 0.0 < val < 130.0:
                        temps.append(val)
                except Exception:
                    pass
            snap.cpu_temp_c = round(max(temps), 1) if temps else None

            rpms: List[int] = []
            for fp in self._fan_paths:
                try:
                    rpm = int(fp.read_text().strip())
                    if rpm >= 0:
                        rpms.append(rpm)
                except Exception:
                    pass
            snap.fan_rpm = max(rpms) if rpms else None

            tc = self._read_throttle_count()
            snap.thermal_throttling = tc > self._last_throttle_count
            self._last_throttle_count = tc

        if self.health:
            latency = (time.perf_counter() - t0) * 1000.0
            self.health.record_ok(
                latency,
                f"cpu={snap.cpu_percent}% temp={snap.cpu_temp_c}C ram={snap.ram_percent}%",
            )
