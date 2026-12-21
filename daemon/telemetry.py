from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional


@dataclass
class TelemetrySnapshot:
    # Core CPU / RAM / Swap
    cpu_percent: float = 0.0
    cpu_per_core: List[float] = field(default_factory=list)
    cpu_freq_mhz: Optional[float] = None
    cpu_temp_c: Optional[float] = None
    fan_rpm: Optional[int] = None
    thermal_throttling: bool = False
    ram_percent: float = 0.0
    ram_available_mb: int = 0
    swap_percent: float = 0.0
    swap_in_kbps: float = 0.0
    swap_out_kbps: float = 0.0

    # Linux PSI (Pressure Stall Information - some avg10 %)
    psi_cpu_some10: float = 0.0
    psi_io_some10: float = 0.0
    psi_mem_some10: float = 0.0

    # Disk & Network throughput
    disk_read_kbps: float = 0.0
    disk_write_kbps: float = 0.0
    disk_percent: float = 0.0
    net_rx_kbps: float = 0.0
    net_tx_kbps: float = 0.0
    uptime_sec: int = 0

    # Battery & Power (UPower / sysfs)
    battery_percent: Optional[int] = None
    battery_plugged: bool = True
    battery_state: str = "unknown"  # charging | discharging | full | unknown
    energy_rate_w: Optional[float] = None
    time_to_empty_min: Optional[int] = None
    time_to_full_min: Optional[int] = None
    battery_warning: str = "none"  # none | low | critical

    # Connectivity (NetworkManager + latency)
    wifi_connected: bool = False
    wifi_ssid: Optional[str] = None
    ethernet_connected: bool = False
    vpn_connected: bool = False
    internet_ok: bool = True
    captive_portal: bool = False
    latency_ms: Optional[float] = None

    # Hardware & Bluetooth
    usb_devices: int = 0
    bt_devices: List[str] = field(default_factory=list)
    bt_audio_connected: bool = False
    external_monitors: int = 0

    # Audio & Media
    mic_active: bool = False
    mic_muted: bool = False
    camera_active: bool = False
    active_audio_streams: int = 0
    output_device_type: str = "speaker"  # speaker | headphones | bluetooth | unknown
    volume_percent: Optional[int] = None

    # GNOME / Session
    screen_locked: bool = False
    user_idle: bool = False
    face_present: bool = False
    active_app: Optional[str] = None
    window_category: str = "other"  # ide | terminal | browser | comms | media | other
    workspace_idx: int = 0
    fullscreen: bool = False
    system_suspending: bool = False

    # Developer Workflow
    git_repo: Optional[str] = None
    git_branch: Optional[str] = None
    git_dirty: bool = False
    git_modified: int = 0
    git_untracked: int = 0
    git_ahead: int = 0
    git_behind: int = 0
    git_conflict: bool = False
    build_status: str = "idle"  # idle | running | passed | failed
    build_tool: Optional[str] = None
    build_fail_streak: int = 0
    test_status: str = "idle"  # idle | running | passed | failed
    shell_running_cmd: Optional[str] = None
    session_minutes: float = 0.0
    commits_today: int = 0
    activity_35d: List[int] = field(default_factory=lambda: [0] * 35)


class DerivedStateTracker:
    """Computes hysteresis-filtered derived states from telemetry to prevent animation flicker."""

    def __init__(self) -> None:
        self.states: Dict[str, bool] = {
            "cpu_high": False,
            "thermal_warning": False,
            "memory_pressure": False,
            "io_pressure": False,
            "disk_nearly_full": False,
            "battery_low": False,
            "battery_critical": False,
            "network_disconnected": False,
            "high_latency": False,
            "deep_focus": False,
            "repo_dirty": False,
        }

    def update(
        self,
        t: TelemetrySnapshot,
        high_cpu_thresh: float = 80.0,
        high_temp_thresh: float = 80.0,
    ) -> Dict[str, bool]:
        # Hysteresis helper
        def hyst(key: str, val: float, high: float, low: float) -> bool:
            cur = self.states[key]
            if not cur and val >= high:
                self.states[key] = True
            elif cur and val <= low:
                self.states[key] = False
            return self.states[key]

        hyst("cpu_high", t.cpu_percent, high_cpu_thresh, max(40.0, high_cpu_thresh - 12.0))
        if t.cpu_temp_c is not None:
            hyst("thermal_warning", t.cpu_temp_c, high_temp_thresh, high_temp_thresh - 8.0)
        else:
            self.states["thermal_warning"] = False

        # PSI distinguishes real contention from high cache/CPU usage
        mem_press = max(t.psi_mem_some10, 100.0 if t.ram_percent >= 92.0 else 0.0)
        hyst("memory_pressure", mem_press, 15.0, 5.0)
        hyst("io_pressure", t.psi_io_some10, 20.0, 6.0)
        hyst("disk_nearly_full", t.disk_percent, 90.0, 86.0)

        if t.battery_percent is not None and not t.battery_plugged:
            hyst("battery_low", 100 - t.battery_percent, 80, 72)  # <=20% on, >28% off
            hyst("battery_critical", 100 - t.battery_percent, 90, 85)  # <=10% on, >15% off
        else:
            self.states["battery_low"] = False
            self.states["battery_critical"] = False

        self.states["network_disconnected"] = not (t.wifi_connected or t.ethernet_connected) or not t.internet_ok
        if t.latency_ms is not None:
            hyst("high_latency", t.latency_ms, 220.0, 140.0)
        else:
            self.states["high_latency"] = False

        self.states["deep_focus"] = (
            t.window_category in ("ide", "terminal")
            and not t.user_idle
            and not t.screen_locked
        )
        self.states["repo_dirty"] = t.git_dirty or t.git_conflict
        return dict(self.states)
