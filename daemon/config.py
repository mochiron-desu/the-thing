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
        "poll_interval_sec": 1.0,
    },
    "character": {
        "name": "The Thing",
        "palette": "cyber_mint",
        "accessory": "none",
    },
    "antigravity": {
        "watch_dirs": [
            "~/.gemini/antigravity-cli",
            "~/.gemini/antigravity",
        ],
        "active_window_sec": 8.0,
        "approval_stall_sec": 6.0,
    },
    "notifications": {
        "priority_apps": ["teams", "microsoft teams", "slack", "google chrome", "thunderbird"],
        "teams_keywords": ["teams", "mentioned you", "sent a message", "meeting", "call"],
        "bubble_ttl_sec": 10.0,
    },
    "media": {
        "detect_raw_audio": True,
    },
    "system": {
        "detect_screen_lock": True,
        "high_cpu_threshold": 80.0,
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
        return max(0.3, float(self.data["server"]["poll_interval_sec"]))

    @property
    def adb_auto_reverse(self) -> bool:
        return bool(self.data["server"]["adb_auto_reverse"])

    @property
    def antigravity_dirs(self) -> List[Path]:
        return [Path(p).expanduser() for p in self.data["antigravity"]["watch_dirs"]]
