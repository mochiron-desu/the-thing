from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Optional

import psutil


@dataclass
class SystemStatus:
    cpu_percent: float = 0.0
    ram_percent: float = 0.0
    battery_percent: Optional[int] = None
    battery_plugged: bool = True
    mic_active: bool = False
    screen_locked: bool = False


async def _check_mic_active() -> bool:
    try:
        proc = await asyncio.create_subprocess_exec(
            "pactl",
            "list",
            "source-outputs",
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
        )
        out, _ = await asyncio.wait_for(proc.communicate(), timeout=2.0)
        text = out.decode("utf-8", errors="replace")
        # Ignore pavucontrol peak meters if any, look for actual active capture
        for block in text.split("Source Output #")[1:]:
            if "Corked: no" in block and "pavucontrol" not in block.lower():
                return True
        return False
    except Exception:
        return False


async def _check_screen_locked() -> bool:
    try:
        proc = await asyncio.create_subprocess_exec(
            "gdbus",
            "call",
            "--session",
            "--dest",
            "org.gnome.ScreenSaver",
            "--object-path",
            "/org/gnome/ScreenSaver",
            "--method",
            "org.gnome.ScreenSaver.GetActive",
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
        )
        out, _ = await asyncio.wait_for(proc.communicate(), timeout=1.5)
        return "(true,)" in out.decode("utf-8", errors="replace").lower()
    except Exception:
        return False


async def poll_system(detect_screen_lock: bool = True) -> SystemStatus:
    cpu = psutil.cpu_percent(interval=None)
    ram = psutil.virtual_memory().percent
    batt = psutil.sensors_battery()

    mic_active, locked = await asyncio.gather(
        _check_mic_active(),
        _check_screen_locked() if detect_screen_lock else asyncio.sleep(0, result=False),
    )

    return SystemStatus(
        cpu_percent=round(cpu, 1),
        ram_percent=round(ram, 1),
        battery_percent=int(round(batt.percent)) if batt else None,
        battery_plugged=bool(batt.power_plugged) if batt else True,
        mic_active=mic_active,
        screen_locked=bool(locked),
    )
