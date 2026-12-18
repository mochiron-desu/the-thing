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

        # 2. Current weather from Open-Meteo (no API key)
        url = (
            f"https://api.open-meteo.com/v1/forecast"
            f"?latitude={lat}&longitude={lon}"
            f"&current=temperature_2m,weather_code,is_day"
        )
        req_wx = urllib.request.Request(url, headers={"User-Agent": "the-thing/1.0"})
        with urllib.request.urlopen(req_wx, timeout=5.0) as resp:
            wx = json.loads(resp.read().decode("utf-8"))

        cur = wx.get("current", {})
        temp = cur.get("temperature_2m")
        code = int(cur.get("weather_code", 0))
        is_day = bool(cur.get("is_day", 0))

        return WeatherStatus(
            condition=_map_wmo_code(code),
            temp_c=int(round(float(temp))) if temp is not None else None,
            city=str(city) if city else None,
            is_day=is_day,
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
