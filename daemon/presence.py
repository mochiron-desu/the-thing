from __future__ import annotations

import json
import logging
import time
import os
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Dict, List, Optional


VALID_STATES = {"present", "away", "unknown", "paused"}
log = logging.getLogger("the_thing.presence")


class RecognizedPresenceTracker:
    """Stores state transitions only, never face images or recognition embeddings."""

    def __init__(
        self,
        path: Path,
        away_after_sec: float = 90.0,
        unknown_after_sec: float = 35.0,
        session_gap_sec: float = 900.0,
        retention_days: int = 90,
        now: Optional[float] = None,
    ) -> None:
        self.path = path.expanduser()
        self.away_after_sec = max(15.0, float(away_after_sec))
        self.unknown_after_sec = max(15.0, float(unknown_after_sec))
        self.session_gap_sec = max(0.0, float(session_gap_sec))
        self.retention_days = max(7, int(retention_days))
        self.events: List[Dict[str, Any]] = self._load_events()
        self.state = "unknown"
        self.reason = "daemon_start"
        self.state_since_ts = time.time() if now is None else now
        self.last_camera_heartbeat_ts = 0.0
        self.last_seen_ts = 0.0
        if self.events:
            last = self.events[-1]
            self.last_seen_ts = float(last.get("last_seen_ts") or 0.0)
            if last.get("state") == "paused":
                self.state = "paused"
                self.reason = "user_paused"
                self.state_since_ts = float(last.get("ts", self.state_since_ts))
            else:
                self._transition("unknown", "daemon_restart", now=now)

    def tracking_status(self, camera_state: str, now: Optional[float] = None) -> None:
        ts = time.time() if now is None else now
        state = str(camera_state).strip().lower()
        if state == "active":
            self.last_camera_heartbeat_ts = ts
            if self.state == "paused":
                self._transition("away", "tracking_resumed", now=ts)
            elif self.state == "unknown":
                self._transition("away", "camera_active_no_match", now=ts)
        elif state == "paused":
            self.last_camera_heartbeat_ts = 0.0
            self._transition("paused", "user_paused", now=ts)
        else:
            self.last_camera_heartbeat_ts = 0.0
            self._transition("unknown", "camera_unavailable", now=ts)

    def recognized(self, now: Optional[float] = None) -> None:
        ts = time.time() if now is None else now
        self.last_camera_heartbeat_ts = ts
        self.last_seen_ts = ts
        self._transition("present", "face_recognized", now=ts)

    def poll(self, now: Optional[float] = None) -> Dict[str, Any]:
        ts = time.time() if now is None else now
        if self.state != "paused":
            if not self.last_camera_heartbeat_ts or ts - self.last_camera_heartbeat_ts > self.unknown_after_sec:
                self._transition("unknown", "camera_heartbeat_stale", now=ts)
            elif self.state == "present" and self.last_seen_ts and ts - self.last_seen_ts > self.away_after_sec:
                self._transition("away", "not_recognized", now=ts)
        return self.snapshot(ts)

    def clear_history(self, now: Optional[float] = None) -> None:
        ts = time.time() if now is None else now
        self.events.clear()
        if self.state == "present":
            self.events.append({
                "ts": round(ts, 3),
                "state": "present",
                "reason": "history_cleared",
                "last_seen_ts": round(self.last_seen_ts, 3) if self.last_seen_ts else None,
            })
        self._persist(ts)

    def snapshot(self, now: Optional[float] = None) -> Dict[str, Any]:
        ts = time.time() if now is None else now
        day_start = datetime.fromtimestamp(ts).replace(hour=0, minute=0, second=0, microsecond=0).timestamp()
        day_end = (datetime.fromtimestamp(ts).replace(hour=0, minute=0, second=0, microsecond=0) + timedelta(days=1)).timestamp()
        sessions: List[tuple[float, float, bool]] = []
        open_start: Optional[float] = None
        first_seen: Optional[float] = None
        last_seen: Optional[float] = None
        unknown_today = False

        for event in self.events:
            event_ts = float(event.get("ts", 0.0))
            state = str(event.get("state", "unknown"))
            event_last_seen = event.get("last_seen_ts")
            if event_last_seen is not None:
                last_seen = float(event_last_seen)
            if state in ("unknown", "paused") and day_start <= event_ts < day_end:
                unknown_today = True
            if state == "present":
                if open_start is None:
                    open_start = event_ts
                first_seen = event_ts if first_seen is None else min(first_seen, event_ts)
                last_seen = float(event.get("last_seen_ts") or event_ts)
            elif open_start is not None:
                end_ts = float(event.get("last_seen_ts") or event_ts)
                sessions.append((open_start, max(open_start, end_ts), state != "paused"))
                open_start = None

        if self.state == "present" and open_start is not None:
            last_seen = self.last_seen_ts or last_seen
            sessions.append((open_start, max(open_start, last_seen or open_start), False))
        elif open_start is not None:
            sessions.append((open_start, max(open_start, last_seen or open_start), False))

        merged_sessions: List[tuple[float, float, bool]] = []
        for start, end, can_continue in sessions:
            if (
                merged_sessions
                and merged_sessions[-1][2]
                and start - merged_sessions[-1][1] <= self.session_gap_sec
            ):
                previous_start, previous_end, _ = merged_sessions[-1]
                merged_sessions[-1] = (previous_start, max(previous_end, end), can_continue)
            else:
                merged_sessions.append((start, end, can_continue))

        today_sessions = 0
        today_seconds = 0.0
        for start, end, _ in sessions:
            clipped_start = max(start, day_start)
            clipped_end = min(end, day_end, ts)
            if clipped_end >= clipped_start and clipped_start < day_end and start < day_end:
                today_seconds += max(0.0, clipped_end - clipped_start)
        for start, end, _ in merged_sessions:
            clipped_start = max(start, day_start)
            clipped_end = min(end, day_end, ts)
            if clipped_end >= clipped_start and clipped_start < day_end and start < day_end:
                today_sessions += 1

        return {
            "state": self.state,
            "reason": self.reason,
            "state_since_ts": round(self.state_since_ts, 3),
            "last_seen_ts": round(self.last_seen_ts, 3) if self.last_seen_ts else None,
            "camera_active": bool(
                self.last_camera_heartbeat_ts
                and ts - self.last_camera_heartbeat_ts <= self.unknown_after_sec
            ),
            "today": {
                "first_seen_ts": round(first_seen, 3) if first_seen is not None else None,
                "last_seen_ts": round(last_seen, 3) if last_seen is not None else None,
                "sessions": today_sessions,
                "recognized_minutes": int(today_seconds // 60),
                "has_unknown_gaps": unknown_today or self.state in ("unknown", "paused"),
            },
        }

    def _transition(self, state: str, reason: str, now: Optional[float] = None) -> None:
        if state not in VALID_STATES:
            raise ValueError(f"invalid recognized-presence state: {state}")
        ts = time.time() if now is None else now
        if state == self.state and reason == self.reason:
            return
        self.state = state
        self.reason = reason
        self.state_since_ts = ts
        event = {
            "ts": round(ts, 3),
            "state": state,
            "reason": reason,
            "last_seen_ts": round(self.last_seen_ts, 3) if self.last_seen_ts else None,
        }
        self.events.append(event)
        self._persist(ts)

    def _load_events(self) -> List[Dict[str, Any]]:
        if not self.path.is_file():
            return []
        cutoff = time.time() - self.retention_days * 86400
        events: List[Dict[str, Any]] = []
        try:
            with self.path.open("r", encoding="utf-8") as stream:
                for line in stream:
                    try:
                        event = json.loads(line)
                    except (json.JSONDecodeError, TypeError):
                        continue
                    if isinstance(event, dict) and float(event.get("ts", 0.0)) >= cutoff:
                        events.append(event)
        except OSError:
            return []
        return events

    def _persist(self, now: float) -> None:
        cutoff = now - self.retention_days * 86400
        self.events = [event for event in self.events if float(event.get("ts", 0.0)) >= cutoff]
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            temporary = self.path.with_suffix(self.path.suffix + ".tmp")
            with temporary.open("w", encoding="utf-8") as stream:
                for event in self.events:
                    stream.write(json.dumps(event, separators=(",", ":")) + "\n")
            os.replace(temporary, self.path)
        except OSError:
            log.exception("Could not persist recognized-presence history")
