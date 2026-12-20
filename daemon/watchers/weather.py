from __future__ import annotations

import asyncio
import json
import time
import urllib.request
from dataclasses import dataclass
from typing import Optional


@dataclass
class WeatherStatus:
    condition: str = "clear"  # clear | cloudy | rain | storm | fog | snow
    temp_c: Optional[int] = None
    city: Optional[str] = None
    is_day: bool = False
    sunrise_min: Optional[int] = None
    sunset_min: Optional[int] = None
    wind_speed_kmh: Optional[float] = None
    wind_dir_deg: Optional[int] = None
    weather_code: Optional[int] = None


def _parse_iso_hhmm_min(raw: object) -> Optional[int]:
    if not isinstance(raw, str) or "T" not in raw:
        return None
    try:
        hhmm = raw.split("T", 1)[1][:5]
        h_s, m_s = hhmm.split(":", 1)
        h, m = int(h_s), int(m_s)
        if 0 <= h <= 23 and 0 <= m <= 59:
            return h * 60 + m
    except Exception:
        return None
    return None


def _map_wmo_code(code: int) -> str:
    if code in (0, 1):
        return "clear"
    if code in (2, 3):
        return "cloudy"
    if code in (45, 48):
        return "fog"
    if code in (51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82):
        return "rain"
    if code in (71, 73, 75, 77, 85, 86):
        return "snow"
    if code in (95, 96, 99):
        return "storm"
    return "clear"


def _fetch_sync() -> Optional[WeatherStatus]:
    try:
        # 1. Approximate location from IP (no API key)
        req_loc = urllib.request.Request(
            "https://ipwho.is/",
            headers={"User-Agent": "the-thing/1.0"},
        )
        with urllib.request.urlopen(req_loc, timeout=5.0) as resp:
            loc = json.loads(resp.read().decode("utf-8"))
        if not loc.get("success", True):
            return None
        lat = loc.get("latitude")
        lon = loc.get("longitude")
        city = loc.get("city")
        if lat is None or lon is None:
            return None

        # 2. Current weather + daily sunrise/sunset from Open-Meteo (no API key)
        url = (
            f"https://api.open-meteo.com/v1/forecast"
            f"?latitude={lat}&longitude={lon}"
            f"&current=temperature_2m,weather_code,is_day,wind_speed_10m,wind_direction_10m"
            f"&daily=sunrise,sunset&timezone=auto&forecast_days=1"
        )
        req_wx = urllib.request.Request(url, headers={"User-Agent": "the-thing/1.0"})
        with urllib.request.urlopen(req_wx, timeout=5.0) as resp:
            wx = json.loads(resp.read().decode("utf-8"))

        cur = wx.get("current", {})
        daily = wx.get("daily", {})
        temp = cur.get("temperature_2m")
        code = int(cur.get("weather_code", 0))
        is_day = bool(cur.get("is_day", 0))
        sunrises = daily.get("sunrise") or []
        sunsets = daily.get("sunset") or []
        sunrise_min = _parse_iso_hhmm_min(sunrises[0]) if sunrises else None
        sunset_min = _parse_iso_hhmm_min(sunsets[0]) if sunsets else None

        return WeatherStatus(
            condition=_map_wmo_code(code),
            temp_c=int(round(float(temp))) if temp is not None else None,
            city=str(city) if city else None,
            is_day=is_day,
            sunrise_min=sunrise_min,
            sunset_min=sunset_min,
            wind_speed_kmh=(float(cur["wind_speed_10m"]) if cur.get("wind_speed_10m") is not None else None),
            wind_dir_deg=(int(cur["wind_direction_10m"]) % 360 if cur.get("wind_direction_10m") is not None else None),
            weather_code=code,
        )
    except Exception:
        return None


class WeatherWatcher:
    """Fetches & caches local weather every 30 minutes without blocking the poll loop."""

    def __init__(self, refresh_sec: float = 1800.0) -> None:
        self.refresh_sec = refresh_sec
        self.latest = WeatherStatus()
        self._last_fetch = 0.0
        self._fetching = False

    async def get(self) -> WeatherStatus:
        now = time.time()
        if not self._fetching and (now - self._last_fetch) >= self.refresh_sec:
            self._fetching = True
            asyncio.create_task(self._refresh())
        return self.latest

    async def _refresh(self) -> None:
        try:
            res = await asyncio.to_thread(_fetch_sync)
            if res is not None:
                self.latest = res
                self._last_fetch = time.time()
            else:
                # Retry in 2 minutes if network failed
                self._last_fetch = time.time() - self.refresh_sec + 120.0
        finally:
            self._fetching = False
