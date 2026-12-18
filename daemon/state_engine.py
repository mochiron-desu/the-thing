from __future__ import annotations

import time
from typing import Any, Dict, Optional

from daemon.config import ConfigStore
from daemon.watchers.antigravity import AntigravityStatus
from daemon.watchers.media import MediaStatus
from daemon.watchers.notifications import NotificationEvent
from daemon.watchers.system import SystemStatus
from daemon.watchers.weather import WeatherStatus


def build_state_payload(
    cfg: ConfigStore,
    agy: AntigravityStatus,
    media: MediaStatus,
    notif: Optional[NotificationEvent],
    sys_status: SystemStatus,
    weather: Optional[WeatherStatus] = None,
) -> Dict[str, Any]:
    high_cpu = float(cfg.data["system"].get("high_cpu_threshold", 80.0))

    # Priority State Machine:
    # 1. on_call (mic active)
    # 2. approval_needed (Antigravity waiting)
    # 3. teams_notif (recent Teams/priority notification)
    # 4. working (Antigravity actively running)
    # 5. media (music/video playing)
    # 6. sleeping (screen locked)
    # 7. overheated (high CPU)
    # 8. idle
    if sys_status.mic_active:
        primary = "on_call"
        mood = "On a call, keeping quiet"
    elif agy.state == "approval_needed":
        primary = "approval_needed"
        mood = agy.detail or "Waiting for your approval!"
    elif notif is not None:
        primary = "teams_notif"
        mood = f"{notif.app}: {notif.summary}" if notif.summary else f"New {notif.app} ping!"
    elif agy.state == "working":
        primary = "working"
        mood = agy.detail or "Antigravity is cooking..."
    elif media.playing:
        primary = "media"
        if media.artist and media.title:
            mood = f"{media.artist} - {media.title}"
        else:
            mood = media.title or "Vibing to music"
    elif sys_status.screen_locked:
        primary = "sleeping"
        mood = "Laptop locked... zzz"
    elif sys_status.cpu_percent >= high_cpu:
        primary = "overheated"
        mood = f"CPU sweating at {sys_status.cpu_percent:.0f}%"
    else:
        primary = "idle"
        mood = "Chilling on your desk"

    char_cfg = cfg.data.get("character", {})

    return {
        "type": "state",
        "timestamp": time.time(),
        "primary_state": primary,
        "mood_text": mood,
        "character": {
            "name": char_cfg.get("name", "The Thing"),
            "palette": char_cfg.get("palette", "cyber_mint"),
            "accessory": char_cfg.get("accessory", "none"),
        },
        "antigravity": {
            "state": agy.state,
            "active_sessions": agy.active_sessions,
            "current_tool": agy.current_tool,
            "detail": agy.detail,
        },
        "media": {
            "playing": media.playing,
            "player": media.player,
            "title": media.title,
            "artist": media.artist,
        },
        "notification": (
            {
                "app": notif.app,
                "summary": notif.summary,
                "body": notif.body,
                "is_teams": notif.is_teams,
            }
            if notif
            else None
        ),
        "system": {
            "cpu_percent": sys_status.cpu_percent,
            "ram_percent": sys_status.ram_percent,
            "battery_percent": sys_status.battery_percent,
            "battery_plugged": sys_status.battery_plugged,
            "mic_active": sys_status.mic_active,
            "screen_locked": sys_status.screen_locked,
        },
        "weather": (
            {
                "condition": weather.condition,
                "temp_c": weather.temp_c,
                "city": weather.city,
                "is_day": weather.is_day,
            }
            if weather
            else None
        ),
    }
