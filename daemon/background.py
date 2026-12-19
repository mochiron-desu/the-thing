from __future__ import annotations

import os
import time
from typing import Dict, List, Optional, Tuple

import psutil

from daemon.telemetry import TelemetrySnapshot

# Process names (as truncated by the kernel to 15 chars) that mean "system is updating"
UPDATER_PROCS = {
    "apt", "apt-get", "aptd", "dpkg", "packagekitd", "unattended-upgr",
    "snapd", "snap", "fwupd", "flatpak", "update-manager", "gnome-software",
}
IGNORED_PROCS = {"swapper", "idle", "kworker", "ksoftirqd", "rcu_sched"}

# Render order on the phone; first entry is what The Thing acts out first
KIND_ORDER = ("updating", "download", "upload", "cpu", "disk", "charging")

DOWNLOAD_KBPS = 400.0
UPLOAD_KBPS = 250.0
DISK_KBPS = 4000.0
CPU_PERCENT = 25.0
HOLD_SEC = 8.0  # keep an activity alive briefly after it dips, so bursty traffic doesn't flicker


def fmt_rate(kbps: float) -> str:
    if kbps >= 1024.0:
        return f"{kbps / 1024.0:.1f} MB/s"
    return f"{kbps:.0f} KB/s"


def _clean_download_name(name: str) -> str:
    for suf in (".crdownload", ".part", ".download", ".tmp"):
        if name.endswith(suf):
            name = name[: -len(suf)]
    return name[:24]


class BackgroundActivityTracker:
    """Summarises what the laptop is doing on its own (downloads, updates, CPU jobs, disk, charging)."""

    def __init__(self, proc_interval_sec: float = 5.0) -> None:
        self.proc_interval_sec = proc_interval_sec
        self._last_seen: Dict[str, float] = {}
        self._entries: Dict[str, Dict[str, object]] = {}
        self._proc_ts = 0.0
        self.top_process: Optional[Tuple[str, float]] = None
        self._ncpu = psutil.cpu_count() or 1
        self._self_pid = os.getpid()

    def _sample_top_process(self, now: float) -> None:
        if (now - self._proc_ts) < self.proc_interval_sec:
            return
        self._proc_ts = now
        best: Optional[Tuple[str, float]] = None
        # process_iter caches Process objects, so cpu_percent is measured since the previous scan
        for p in psutil.process_iter(["name", "cpu_percent"]):
            try:
                if p.pid == self._self_pid:
                    continue
                name = (p.info.get("name") or "").strip()
                cpu = float(p.info.get("cpu_percent") or 0.0) / self._ncpu
            except Exception:
                continue
            if not name or name.split("/")[0] in IGNORED_PROCS:
                continue
            if best is None or cpu > best[1]:
                best = (name, cpu)
        self.top_process = best

    def update(
        self,
        snap: TelemetrySnapshot,
        partial_downloads: Optional[List[str]] = None,
        now: Optional[float] = None,
    ) -> List[Dict[str, object]]:
        now = time.time() if now is None else now
        self._sample_top_process(now)
        partial_downloads = partial_downloads or []
        found: List[Tuple[str, str, float]] = []

        if partial_downloads or snap.net_rx_kbps >= DOWNLOAD_KBPS:
            label = f"Downloading {fmt_rate(snap.net_rx_kbps)}"
            if partial_downloads:
                label += f" · {_clean_download_name(partial_downloads[0])}"
            found.append(("download", label, min(1.0, snap.net_rx_kbps / 5000.0)))

        if snap.net_tx_kbps >= UPLOAD_KBPS:
            found.append(("upload", f"Uploading {fmt_rate(snap.net_tx_kbps)}", min(1.0, snap.net_tx_kbps / 3000.0)))

        top = self.top_process
        if top and top[0] in UPDATER_PROCS and top[1] >= 2.0:
            found.append(("updating", f"Installing updates ({top[0]})", min(1.0, top[1] / 50.0)))
        elif snap.cpu_percent >= CPU_PERCENT:
            who = f"{top[0][:16]} " if top and top[1] >= 5.0 else ""
            found.append(("cpu", f"Crunching {who}{snap.cpu_percent:.0f}% CPU", min(1.0, snap.cpu_percent / 100.0)))

        disk = snap.disk_read_kbps + snap.disk_write_kbps
        if disk >= DISK_KBPS:
            found.append(("disk", f"Disk busy {fmt_rate(disk)}", min(1.0, disk / 60000.0)))

        if snap.battery_state == "charging" and snap.battery_percent is not None:
            found.append(("charging", f"Charging {snap.battery_percent}%", snap.battery_percent / 100.0))

        for kind, label, intensity in found:
            self._last_seen[kind] = now
            self._entries[kind] = {"kind": kind, "label": label, "intensity": round(float(intensity), 2)}

        return [
            self._entries[k]
            for k in KIND_ORDER
            if k in self._last_seen and (now - self._last_seen[k]) <= HOLD_SEC
        ]
