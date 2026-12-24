from __future__ import annotations

import time
from typing import Any, Dict, List, Optional

from daemon.config import ConfigStore
from daemon.events import EventBus, NormalizedEvent
from daemon.telemetry import DerivedStateTracker, TelemetrySnapshot
from daemon.watchers.antigravity import AntigravityStatus, agent_display_name, map_agent_phase
from daemon.watchers.hydration import WaterReminder
from daemon.watchers.media import MediaStatus
from daemon.watchers.notifications import NotificationEvent
from daemon.watchers.weather import WeatherStatus


class LayeredStateResolver:
    """
    Resolves telemetry, discrete events, and derived states into:
    1. Backward-compatible `primary_state` + `mood_text`
    2. 7-dimension `layers` model so states (coding + music + thermal + notif + weather) coexist cleanly
    with cooldown/dwell smoothing to avoid flicker.
    """

    def __init__(self) -> None:
        self._last_base = "idle"
        self._last_base_ts = 0.0
        self.derived_tracker = DerivedStateTracker()

    def build_payload(
        self,
        cfg: ConfigStore,
        agy: AntigravityStatus,
        media: MediaStatus,
        notif: Optional[NotificationEvent],
        snap: TelemetrySnapshot,
        bus: EventBus,
        weather: Optional[WeatherStatus] = None,
        adb_devices: int = 0,
        background: Optional[List[Dict[str, Any]]] = None,
        connector: Optional[Dict[str, Any]] = None,
        water: Optional[WaterReminder] = None,
        hydration_status: Optional[Dict[str, Any]] = None,
        recap: Optional[Dict[str, Any]] = None,
        notif_history: Optional[List[Dict[str, Any]]] = None,
        led_board: Optional[Dict[str, Any]] = None,
        presence: Optional[Dict[str, Any]] = None,
        approvals: Optional[List[Dict[str, Any]]] = None,
        toast: Optional[Dict[str, Any]] = None,
        rules_active: Optional[List[str]] = None,
        quota: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        now = time.time()
        approval_list = approvals or []
        locked = bool(snap.screen_locked or snap.system_suspending)
        high_cpu = float(cfg.data["system"].get("high_cpu_threshold", 80.0))
        high_temp = float(cfg.data["system"].get("high_temp_threshold", 80.0))
        derived = self.derived_tracker.update(snap, high_cpu_thresh=high_cpu, high_temp_thresh=high_temp)

        # 1. Backward-compatible primary_state
        if snap.screen_locked or snap.system_suspending:
            primary = "sleeping"
            mood = "Laptop locked... zzz"
        elif snap.mic_active:
            primary = "on_call"
            mood = "On a call, keeping quiet"
        elif approval_list:
            primary = "approval_needed"
            first = approval_list[0]
            mood = str(first.get("detail") or first.get("tool") or "Waiting for your approval!")
        elif agy.state == "approval_needed":
            primary = "approval_needed"
            mood = agy.detail or "Waiting for your approval!"
        elif notif is not None:
            primary = "teams_notif"
            mood = f"{notif.app}: {notif.summary}" if notif.summary else f"New {notif.app} ping!"
        elif water is not None:
            primary = "water_reminder"
            mood = water.mood_text
        elif agy.state == "working":
            primary = "working"
            mood = agy.detail or f"{agent_display_name(agy.source)} is cooking..."
        elif snap.build_status == "running":
            primary = "working"
            mood = f"Building ({snap.build_tool or 'project'})..."
        elif snap.test_status == "running":
            primary = "working"
            mood = "Running tests..."
        elif media.playing:
            primary = "media"
            if media.artist and media.title:
                mood = f"{media.artist} - {media.title}"
            else:
                mood = media.title or "Vibing to music"
        elif derived["cpu_high"] or derived["thermal_warning"]:
            primary = "overheated"
            if snap.cpu_temp_c is not None and derived["thermal_warning"]:
                mood = f"Warm at {snap.cpu_temp_c:.0f}C ({snap.cpu_percent:.0f}% CPU)"
            else:
                mood = f"CPU sweating at {snap.cpu_percent:.0f}%"
        else:
            primary = "idle"
            if snap.face_present:
                mood = "At the Desk"
            elif snap.user_idle:
                mood = "Taking a breather"
            elif snap.window_category == "ide":
                mood = "Deep in the code"
            elif snap.window_category == "terminal":
                mood = "Working in terminal"
            elif snap.window_category == "browser":
                mood = "Browsing & researching"
            else:
                mood = "Chilling on your desk"

        # 2. Layered Base Activity (with 2.0s dwell smoothing for non-urgent transitions)
        if snap.screen_locked or snap.system_suspending:
            candidate_base = "sleeping"
        elif snap.mic_active:
            candidate_base = "call"
        elif approval_list or agy.state == "approval_needed":
            candidate_base = "approval"
        elif water is not None:
            candidate_base = "water"
        elif snap.build_status == "running":
            candidate_base = "build_running"
        elif snap.test_status == "running":
            candidate_base = "testing"
        elif agy.state == "working":
            candidate_base = "coding"
        elif snap.face_present:
            candidate_base = "idle"
        elif snap.window_category == "ide" and not snap.user_idle:
            candidate_base = "coding"
        elif snap.window_category == "terminal" and not snap.user_idle:
            candidate_base = "terminal"
        elif snap.window_category == "browser" and not snap.user_idle:
            candidate_base = "browser"
        elif media.playing:
            candidate_base = "media_chill"
        elif snap.user_idle:
            candidate_base = "reading"
        else:
            candidate_base = "idle"

        urgent = candidate_base in ("call", "approval", "sleeping", "water")
        if urgent or candidate_base == self._last_base or (now - self._last_base_ts) >= 2.0:
            self._last_base = candidate_base
            self._last_base_ts = now
        base_activity = self._last_base

        # 3. Accessory override layer
        if snap.mic_active:
            acc_override = "headset"
        elif snap.build_status == "running":
            acc_override = "goggles"
        elif approval_list or agy.state == "approval_needed":
            acc_override = "amber_flag"
        elif snap.vpn_connected:
            acc_override = "disguise_vpn"
        elif media.playing or snap.bt_audio_connected or snap.output_device_type in ("headphones", "bluetooth"):
            acc_override = "headphones"
        else:
            acc_override = "none"

        # 4. Character overlay layer
        if derived["thermal_warning"] or derived["cpu_high"]:
            overlay = "sweat"
        elif derived["memory_pressure"] or derived["io_pressure"]:
            overlay = "papers_clutter"
        elif media.playing:
            overlay = "music_notes"
        elif derived["battery_critical"]:
            overlay = "tired"
        else:
            overlay = "none"

        # 5. Temporary reaction from bounded EventBus
        reaction_ev: Optional[NormalizedEvent] = bus.active_reaction(now)
        reaction_obj = (
            {
                "id": reaction_ev.id,
                "type": reaction_ev.type,
                "source": reaction_ev.source,
                "ttl_sec": reaction_ev.ttl_sec,
                "data": reaction_ev.data,
            }
            if reaction_ev
            else None
        )

        # 6. Object & environment layers
        desk_clutter = 0
        if snap.git_dirty:
            desk_clutter += 1
        if snap.ram_percent >= 75.0 or derived["memory_pressure"]:
            desk_clutter += 1
        if snap.git_conflict or derived["io_pressure"]:
            desk_clutter += 1

        # 7. Background activity showcase: only when The Thing is idle and the user is away
        bg_list = background or []
        bg_active = primary == "idle" and snap.user_idle and not snap.screen_locked and bool(bg_list)
        if bg_active:
            mood = str(bg_list[0]["label"])

        char_cfg = cfg.data.get("character", {})
        # Privacy: while the laptop is locked, only a generic notification reaches the phone.
        notif_payload: Optional[Dict[str, Any]] = None
        if notif is not None:
            if locked:
                notif_payload = {
                    "app": "Notification",
                    "summary": "New notification",
                    "body": "",
                    "is_teams": False,
                    "locked": True,
                }
            else:
                notif_payload = {
                    "app": notif.app,
                    "summary": notif.summary,
                    "body": notif.body,
                    "is_teams": notif.is_teams,
                    "locked": False,
                }
        toast_payload: Optional[Dict[str, Any]] = None
        if toast is not None:
            if locked:
                toast_payload = {
                    "id": toast.get("id"),
                    "app": "Notification",
                    "title": "New notification",
                    "text": "",
                    "wake": bool(toast.get("wake", False)),
                    "expires_at": toast.get("expires_at"),
                    "locked": True,
                }
            else:
                toast_payload = {**toast, "locked": bool(toast.get("locked", False))}
        return {
            "schema": "2.0",
            "type": "state",
            "timestamp": round(now, 3),
            "primary_state": primary,
            "mood_text": mood,
            "character": {
                "name": char_cfg.get("name", "The Thing"),
                "palette": char_cfg.get("palette", "cyber_mint"),
                "accessory": char_cfg.get("accessory", "none"),
                "pack": char_cfg.get("pack", ""),
            },
            "antigravity": {
                "state": agy.state,
                "active_sessions": agy.active_sessions,
                "current_tool": agy.current_tool,
                "detail": agy.detail,
                "phase": agy.phase,
                "source": agy.source,
            },
            "media": {
                "playing": media.playing,
                "player": media.player,
                "title": media.title,
                "artist": media.artist,
                "album": media.album,
            },
            "notification": notif_payload,
            "notification_history": [] if locked else (notif_history or []),
            "approvals": {
                "active": approval_list,
                "count": len(approval_list),
            },
            "toast": toast_payload,
            "rules": {
                "active": rules_active or [],
            },
            "quota": quota or {
                "available": False,
                "source": "antigravity",
                "groups": [],
                "lowest": None,
                "updated_at": None,
            },
            "system": {
                "cpu_percent": snap.cpu_percent,
                "ram_percent": snap.ram_percent,
                "battery_percent": snap.battery_percent,
                "battery_plugged": snap.battery_plugged,
                "mic_active": snap.mic_active,
                "screen_locked": snap.screen_locked,
            },
            "telemetry": {
                "cpu_freq_mhz": snap.cpu_freq_mhz,
                "cpu_temp_c": snap.cpu_temp_c,
                "fan_rpm": snap.fan_rpm,
                "thermal_throttling": snap.thermal_throttling,
                "ram_available_mb": snap.ram_available_mb,
                "swap_percent": snap.swap_percent,
                "psi_cpu": snap.psi_cpu_some10,
                "psi_io": snap.psi_io_some10,
                "psi_mem": snap.psi_mem_some10,
                "disk_read_kbps": snap.disk_read_kbps,
                "disk_write_kbps": snap.disk_write_kbps,
                "disk_percent": snap.disk_percent,
                "net_rx_kbps": snap.net_rx_kbps,
                "net_tx_kbps": snap.net_tx_kbps,
                "battery_state": snap.battery_state,
                "energy_rate_w": snap.energy_rate_w,
                "wifi_connected": snap.wifi_connected,
                "vpn_connected": snap.vpn_connected,
                "internet_ok": snap.internet_ok,
                "latency_ms": snap.latency_ms,
                "bt_devices": len(snap.bt_devices),
                "bt_audio": snap.bt_audio_connected,
                "external_monitors": snap.external_monitors,
                "active_audio_streams": snap.active_audio_streams,
                "mic_muted": snap.mic_muted,
                "output_device": snap.output_device_type,
                "window_category": snap.window_category,
                "workspace_idx": snap.workspace_idx,
                "fullscreen": snap.fullscreen,
                "user_idle": snap.user_idle,
                "git_branch": snap.git_branch,
                "git_dirty": snap.git_dirty,
                "build_status": snap.build_status,
                "test_status": snap.test_status,
                "adb_devices": adb_devices,
            },
            "derived": derived,
            "layers": {
                "base": base_activity,
                "accessory_override": acc_override,
                "overlay": overlay,
                "objects": {
                    "code_speed": round(max(0.4, min(3.5, snap.cpu_percent / 28.0)), 2),
                    "desk_clutter": desk_clutter,
                    "fan_spin": derived["thermal_warning"] or derived["cpu_high"] or (snap.fan_rpm or 0) > 0,
                    "router_ok": (snap.wifi_connected or snap.ethernet_connected) and snap.internet_ok,
                    "vpn_shield": snap.vpn_connected,
                    "phone_glow": adb_devices > 0 or notif is not None,
                    "second_monitor": snap.external_monitors > 0,
                    "charging_led": snap.battery_state in ("charging", "full"),
                    "battery_low": derived["battery_low"],
                    "mic_muted": snap.mic_muted,
                },
                "environment": {
                    "heat_shimmer": derived["thermal_warning"],
                    "dim_lights": snap.screen_locked or snap.user_idle,
                    "confetti": reaction_ev is not None and reaction_ev.type in ("build.succeeded", "test.passed", "power.full", "agent.completed"),
                },
                "reaction": reaction_obj,
            },
            "background": {"active": bg_active, "activities": bg_list},
            "connector": connector
            or {
                "enabled": True,
                "available": False,
                "health": "unavailable",
                "active_node": None,
                "online_count": 0,
                "total_count": 0,
                "checked_ts": None,
                "nodes": [],
            },
            "hydration": hydration_status
            or (
                {
                    "enabled": True,
                    "active": True,
                    "slot": water.slot,
                    "next_slot": None,
                    "completed_today": water.completed_today,
                    "total_today": water.total_today,
                    "schedule": [],
                }
                if water
                else {
                    "enabled": True,
                    "active": False,
                    "slot": None,
                    "next_slot": None,
                    "completed_today": 0,
                    "total_today": 0,
                    "schedule": [],
                }
            ),
            "recap": recap
            or {
                "active": False,
                "id": None,
                "away_sec": 0,
                "summary": None,
                "items": [],
            },
            "presence": presence or {
                "state": "unknown",
                "reason": "unavailable",
                "state_since_ts": now,
                "last_seen_ts": None,
                "camera_active": False,
                "today": {
                    "first_seen_ts": None,
                    "last_seen_ts": None,
                    "sessions": 0,
                    "recognized_minutes": 0,
                    "has_unknown_gaps": True,
                },
            },
            "led_board": led_board
            or {
                "mode": "info",
                "text": "CHILL",
                "alert_id": None,
                "buzzer": False,
            },
            "weather": (
                {
                    "condition": weather.condition,
                    "temp_c": weather.temp_c,
                    "city": weather.city,
                    "is_day": weather.is_day,
                    "sunrise_min": weather.sunrise_min,
                    "sunset_min": weather.sunset_min,
                    "wind_speed_kmh": weather.wind_speed_kmh,
                    "wind_dir_deg": weather.wind_dir_deg,
                    "weather_code": weather.weather_code,
                }
                if weather
                else None
            ),
            "senses": {
                "wind_speed_kmh": weather.wind_speed_kmh if weather else None,
                "wind_dir_deg": weather.wind_dir_deg if weather else None,
                "weather_code": weather.weather_code if weather else None,
                "is_day": weather.is_day if weather else None,
                "sunrise": (
                    f"{weather.sunrise_min // 60:02d}:{weather.sunrise_min % 60:02d}"
                    if weather and weather.sunrise_min is not None
                    else None
                ),
                "sunset": (
                    f"{weather.sunset_min // 60:02d}:{weather.sunset_min % 60:02d}"
                    if weather and weather.sunset_min is not None
                    else None
                ),
                "session_minutes": round(snap.session_minutes, 1),
                "build_fail_streak": snap.build_fail_streak,
                "commits_today": snap.commits_today,
                "activity_35d": list(snap.activity_35d),
                "agent_phase": map_agent_phase(agy),
            },
        }
