from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, List
import yaml


DEFAULT_CONFIG: Dict[str, Any] = {
    "server": {
        "host": "127.0.0.1",
        "port": 27190,
        "adb_auto_reverse": True,
        "adb_auto_launch": True,
        "adb_require_trust": True,
        "adb_auto_trust_initial": True,
        "adb_trust_path": "~/.config/the-thing/trusted_usb.json",
        "poll_interval_sec": 1.0,
        "heartbeat_sec": 15.0,
    },
    "character": {
        "name": "The Thing",
        "palette": "cyber_mint",
        "accessory": "none",
        "pack": "",
    },
    "quota": {
        "enabled": True,
        "interval_sec": 120.0,
        "snapshot_interval_sec": 300.0,
        "history_path": "~/.local/state/the-thing/quota-history.json",
        "history_days": 8,
        "binary": "",
    },
    "approvals": {
        "enabled": True,
        "host": "127.0.0.1",
        "port": 27192,
        "timeout_sec": 120.0,
        "max_pending": 8,
    },
    "wifi_link": {
        "enabled": True,
        "host": "0.0.0.0",
        "port": 27193,
        "code_ttl_sec": 300.0,
        "state_path": "~/.config/the-thing/wifi-link.json",
        "tls_dir": "~/.config/the-thing/tls",
    },
    "rules": [],
    "antigravity": {
        "enabled": True,
        "watch_dirs": [
            "~/.gemini/antigravity-cli",
            "~/.gemini/antigravity",
        ],
        "active_window_sec": 8.0,
        "approval_stall_sec": 6.0,
    },
    "agents": {
        "codex": {
            "enabled": True,
            "sessions_dir": "~/.codex/sessions",
            "active_window_sec": 8.0,
            "approval_stall_sec": 6.0,
        },
        "freebuff": {
            "enabled": True,
            "desktop_dir": "~/.config/freebuff-desktop",
            "active_window_sec": 8.0,
            "approval_stall_sec": 6.0,
        },
    },
    "notifications": {
        "enabled": True,
        "priority_apps": ["teams", "microsoft teams", "slack", "google chrome", "thunderbird"],
        "teams_keywords": ["teams", "mentioned you", "sent a message", "meeting", "call"],
        "bubble_ttl_sec": 10.0,
        "include_body": True,
    },
    "media": {
        "enabled": True,
        "detect_raw_audio": True,
    },
    "system": {
        "enabled": True,
        "detect_screen_lock": True,
        "high_cpu_threshold": 80.0,
        "high_temp_threshold": 80.0,
        "psi_interval_sec": 2.0,
        "thermal_interval_sec": 3.0,
        "battery_interval_sec": 15.0,
    },
    "connectivity": {
        "enabled": True,
        "expose_ssid": True,
        "ping_host": "1.1.1.1",
        "ping_port": 443,
        "ping_interval_sec": 15.0,
    },
    "hardware": {
        "enabled": True,
    },
    "gnome": {
        "enabled": True,
        "idle_timeout_ms": 120000,
    },
    "developer": {
        "enabled": True,
        "watched_repos": [
            "/home/surajwork/Coding/misc/the-thing",
        ],
        "git_reconcile_sec": 15.0,
    },
    "filesystem": {
        "enabled": True,
        "watch_dirs": [
            "~/Downloads",
        ],
        "poll_sec": 2.5,
    },
    "connector": {
        "enabled": True,
        "url": "http://127.0.0.1:8765/api/peer/nodes",
        "secret_path": "/home/surajwork/Coding/misc/telegram-antigravity-connector/.peer_secret",
        "poll_sec": 10.0,
    },
    "recap": {
        "enabled": True,
        "ttl_sec": 14.0,
    },
    "security_bridge": {
        "enabled": True,
        "host": "127.0.0.1",
        "port": 27194,
        "connector_url": "http://127.0.0.1:8765",
        "devices_path": "/home/surajwork/Coding/misc/telegram-antigravity-connector/.mesh_devices.json",
        "connector_secret_path": "/home/surajwork/Coding/misc/telegram-antigravity-connector/.peer_secret",
        "device_id": "the-thing",
        "outbox_path": "~/.local/state/the-thing/security_outbox.jsonl",
        "ack_timeout_sec": 2.5,
        "poll_sec": 5.0,
        "stream_enabled": True,
        "stream_connect_ttl_sec": 60.0,
        "stream_max_duration_sec": 180.0,
        "stream_consent_timeout_sec": 20.0,
    },
    "presence": {
        "away_after_sec": 90.0,
        "unknown_after_sec": 35.0,
        "session_gap_sec": 900.0,
        "retention_days": 90,
        "state_path": "~/.local/state/the-thing/recognized-presence.jsonl",
    },
    "web_trigger": {
        "enabled": True,
        "host": "127.0.0.1",
        "port": 27191,
        "default_ttl_sec": 0.0,
        "per_ip_limit": 1,
        "per_ip_window_sec": 60.0,
        "global_cooldown_sec": 6.0,
        "allowed_origins": [
            "https://mochiron-desu.github.io",
            "http://localhost",
            "http://127.0.0.1",
        ],
        "shared_secret": "",
    },
}


def _deep_merge(base: Dict[str, Any], override: Dict[str, Any]) -> Dict[str, Any]:
    out = dict(base)
    for k, v in override.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _deep_merge(out[k], v)
        else:
            out[k] = v
    return out


@dataclass
class ConfigStore:
    path: Path
    data: Dict[str, Any] = field(default_factory=lambda: dict(DEFAULT_CONFIG))
    _last_mtime: float = 0.0

    def reload_if_changed(self) -> bool:
        try:
            stat = self.path.stat()
        except FileNotFoundError:
            return False
        if stat.st_mtime <= self._last_mtime:
            return False
        try:
            raw = yaml.safe_load(self.path.read_text(encoding="utf-8")) or {}
            if isinstance(raw, dict):
                self.data = _deep_merge(DEFAULT_CONFIG, raw)
                self._last_mtime = stat.st_mtime
                return True
        except Exception:
            pass
        return False

    @property
    def host(self) -> str:
        return str(self.data["server"]["host"])

    @property
    def port(self) -> int:
        return int(self.data["server"]["port"])

    @property
    def poll_interval(self) -> float:
        return max(0.5, float(self.data["server"]["poll_interval_sec"]))

    @property
    def heartbeat_sec(self) -> float:
        return max(5.0, float(self.data["server"].get("heartbeat_sec", 15.0)))

    @property
    def adb_auto_reverse(self) -> bool:
        return bool(self.data["server"]["adb_auto_reverse"])

    @property
    def antigravity_dirs(self) -> List[Path]:
        return [Path(p).expanduser() for p in self.data["antigravity"]["watch_dirs"]]

    @property
    def codex_sessions_dir(self) -> Path:
        return Path(str(self.data.get("agents", {}).get("codex", {}).get("sessions_dir", "~/.codex/sessions"))).expanduser()

    @property
    def freebuff_desktop_dir(self) -> Path:
        return Path(str(self.data.get("agents", {}).get("freebuff", {}).get("desktop_dir", "~/.config/freebuff-desktop"))).expanduser()

    @property
    def watched_repos(self) -> List[Path]:
        return [Path(p).expanduser() for p in self.data.get("developer", {}).get("watched_repos", [])]

    @property
    def fs_watch_dirs(self) -> List[Path]:
        return [Path(p).expanduser() for p in self.data.get("filesystem", {}).get("watch_dirs", [])]
