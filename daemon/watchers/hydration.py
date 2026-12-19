from __future__ import annotations

import datetime as dt
import json
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

from daemon.events import EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot

DEFAULT_SCHEDULE = [
    "09:30",
    "11:00",
    "12:30",
    "14:30",
    "16:00",
    "17:30",
    "19:30",
    "21:30",
]


def _parse_hhmm(raw: str) -> Optional[Tuple[int, int]]:
    try:
        parts = raw.strip().split(":")
        if len(parts) != 2:
            return None
        h, m = int(parts[0]), int(parts[1])
        if 0 <= h <= 23 and 0 <= m <= 59:
            return h, m
    except Exception:
        pass
    return None


@dataclass
class WaterReminder:
    slot: str
    completed_today: int
    total_today: int
    mood_text: str


class HydrationScheduler:
    """
    Plans hydration reminders across the day at scheduled local times.
    Holds a due slot while the laptop is locked or on a call, and keeps an active
    reminder up until dismissed from the phone or `reminder_ttl_sec` elapses.
    """

    def __init__(
        self,
        bus: EventBus,
        schedule: Optional[List[str]] = None,
        reminder_ttl_sec: float = 90.0,
        state_path: Optional[Path] = None,
    ) -> None:
        self.bus = bus
        self.schedule: List[str] = list(schedule or DEFAULT_SCHEDULE)
        self.reminder_ttl_sec = reminder_ttl_sec
        self.state_path: Optional[Path] = state_path.expanduser() if state_path else None

        self._day: Optional[dt.date] = None
        self._fired_slots: Set[str] = set()
        self._pending_slot: Optional[str] = None
        self._active_slot: Optional[str] = None
        self._active_since: float = 0.0
        self._drank_count: int = 0

    def _load_persisted(self, today: dt.date) -> bool:
        if not self.state_path or not self.state_path.is_file():
            return False
        try:
            raw = json.loads(self.state_path.read_text(encoding="utf-8"))
            if raw.get("day") != today.isoformat():
                return False
            self._fired_slots = {str(s) for s in (raw.get("fired_slots") or [])}
            self._drank_count = max(0, int(raw.get("drank_count", 0)))
            return True
        except Exception:
            return False

    def _save_persisted(self) -> None:
        if not self.state_path or self._day is None:
            return
        try:
            self.state_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.state_path.with_suffix(".tmp")
            tmp.write_text(
                json.dumps(
                    {
                        "day": self._day.isoformat(),
                        "fired_slots": sorted(self._fired_slots),
                        "drank_count": self._drank_count,
                    }
                ),
                encoding="utf-8",
            )
            tmp.replace(self.state_path)
        except Exception:
            pass

    def _ensure_day(self, local_dt: dt.datetime) -> None:
        today = local_dt.date()
        if self._day == today:
            return
        is_first_boot = self._day is None
        self._day = today
        self._fired_slots.clear()
        self._pending_slot = None
        self._active_slot = None
        self._drank_count = 0

        if is_first_boot and self._load_persisted(today):
            return

        if is_first_boot:
            # Mark slots more than 15 minutes in the past as already elapsed today
            now_min = local_dt.hour * 60 + local_dt.minute
            for s in self.schedule:
                hm = _parse_hhmm(s)
                if hm is not None and (hm[0] * 60 + hm[1]) < (now_min - 15):
                    self._fired_slots.add(s)
                    self._drank_count += 1
        self._save_persisted()

    def trigger_now(self, now: Optional[float] = None, local_dt: Optional[dt.datetime] = None) -> None:
        ts = time.time() if now is None else now
        ldt = local_dt or dt.datetime.fromtimestamp(ts)
        self._ensure_day(ldt)
        self._active_slot = ldt.strftime("%H:%M")
        self._active_since = ts
        self.bus.emit(
            NormalizedEvent("hydration.reminder", "hydration", {"slot": self._active_slot}, priority=82, ttl_sec=6.0)
        )

    def dismiss(self, drank: bool = True) -> None:
        if self._active_slot is not None:
            if drank:
                self._drank_count = min(len(self.schedule), self._drank_count + 1)
            self._active_slot = None
            self._pending_slot = None
            self._save_persisted()

    def log_sip(self, now: Optional[float] = None, local_dt: Optional[dt.datetime] = None) -> None:
        ts = time.time() if now is None else now
        ldt = local_dt or dt.datetime.fromtimestamp(ts)
        self._ensure_day(ldt)
        if self._active_slot is not None:
            self.dismiss(drank=True)
            return
        self._drank_count = min(max(1, len(self.schedule)), self._drank_count + 1)
        self._save_persisted()

    def status(
        self,
        enabled: bool = True,
        now: Optional[float] = None,
        local_dt: Optional[dt.datetime] = None,
    ) -> Dict[str, Any]:
        ts = time.time() if now is None else now
        ldt = local_dt or dt.datetime.fromtimestamp(ts)
        self._ensure_day(ldt)
        total = max(1, len(self.schedule))
        next_slot: Optional[str] = None
        if enabled and self.schedule:
            now_min = ldt.hour * 60 + ldt.minute
            for s in self.schedule:
                hm = _parse_hhmm(s)
                if hm is not None and s not in self._fired_slots and (hm[0] * 60 + hm[1]) > now_min:
                    next_slot = s
                    break
            if next_slot is None:
                next_slot = self.schedule[0]
        return {
            "enabled": enabled,
            "active": enabled and self._active_slot is not None,
            "slot": self._active_slot if enabled else None,
            "next_slot": next_slot,
            "completed_today": self._drank_count,
            "total_today": total,
            "schedule": list(self.schedule),
        }

    def poll(
        self,
        snap: TelemetrySnapshot,
        enabled: bool = True,
        now: Optional[float] = None,
        local_dt: Optional[dt.datetime] = None,
    ) -> Optional[WaterReminder]:
        if not enabled:
            self._active_slot = None
            self._pending_slot = None
            return None

        ts = time.time() if now is None else now
        ldt = local_dt or dt.datetime.fromtimestamp(ts)
        self._ensure_day(ldt)

        now_min = ldt.hour * 60 + ldt.minute
        for s in self.schedule:
            hm = _parse_hhmm(s)
            if hm is None or s in self._fired_slots:
                continue
            slot_min = hm[0] * 60 + hm[1]
            if now_min >= slot_min:
                self._fired_slots.add(s)
                # Replace any older unfired pending slot so reminders never pile up back-to-back
                self._pending_slot = s
                self._save_persisted()

        # Auto-expire active reminder after TTL so an unattended desk doesn't chime forever
        if self._active_slot is not None and (ts - self._active_since) >= self.reminder_ttl_sec:
            self._active_slot = None

        can_interrupt = not snap.screen_locked and not snap.system_suspending and not snap.mic_active
        if not can_interrupt:
            return None

        if self._active_slot is None and self._pending_slot is not None:
            self._active_slot = self._pending_slot
            self._pending_slot = None
            self._active_since = ts
            self.bus.emit(
                NormalizedEvent("hydration.reminder", "hydration", {"slot": self._active_slot}, priority=82, ttl_sec=6.0)
            )

        if self._active_slot is None:
            return None

        total = max(1, len(self.schedule))
        step_num = min(total, self._drank_count + 1)
        return WaterReminder(
            slot=self._active_slot,
            completed_today=self._drank_count,
            total_today=total,
            mood_text=f"Water break! Grab a sip ({step_num}/{total} today)",
        )
