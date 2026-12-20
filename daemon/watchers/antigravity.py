from __future__ import annotations

import json
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from daemon.events import CollectorHealth, EventBus, NormalizedEvent


@dataclass
class AntigravityStatus:
    state: str = "idle"  # idle | working | approval_needed
    active_sessions: int = 0
    current_tool: Optional[str] = None
    detail: Optional[str] = None
    phase: str = "idle"  # idle | reading | coding | executing | testing | approval


# Cache transcript tail parse by (path_str -> (mtime, size, AntigravityStatus))
_CACHE: Dict[str, Tuple[float, int, AntigravityStatus]] = {}


def _read_tail_lines(path: Path, max_bytes: int = 16384) -> List[str]:
    try:
        size = path.stat().st_size
        with path.open("rb") as f:
            if size > max_bytes:
                f.seek(size - max_bytes)
            chunk = f.read().decode("utf-8", errors="replace")
        lines = chunk.splitlines()
        if size > max_bytes and lines:
            lines = lines[1:]
        return lines
    except Exception:
        return []


def _classify_tool_phase(tool_name: Optional[str]) -> str:
    if not tool_name:
        return "coding"
    t = tool_name.lower()
    if any(k in t for k in ("read", "grep", "find", "list", "search")):
        return "reading"
    if any(k in t for k in ("write", "edit", "replace")):
        return "coding"
    if "run_command" in t:
        return "executing"
    if "ask" in t:
        return "approval"
    return "executing"


def map_agent_phase(agy: AntigravityStatus) -> str:
    """Map internal AntigravityStatus to PRD senses.agent_phase enum."""
    if agy.state == "approval_needed" or agy.phase == "approval":
        return "waiting"
    if agy.state == "idle":
        return "idle"
    return {
        "reading": "reading",
        "coding": "editing",
        "executing": "running",
        "testing": "running",
        "approval": "waiting",
        "idle": "idle",
    }.get(agy.phase, "thinking")


def inspect_antigravity(
    watch_dirs: List[Path],
    active_window_sec: float = 8.0,
    approval_stall_sec: float = 6.0,
    bus: Optional[EventBus] = None,
    health: Optional[CollectorHealth] = None,
) -> AntigravityStatus:
    t0 = time.perf_counter()
    now = time.time()
    active_conv_ids: List[Tuple[float, int, Path, str]] = []

    for base in watch_dirs:
        presence_dir = base / "presence"
        if not presence_dir.is_dir():
            continue
        try:
            for lock_file in presence_dir.glob("*.lock"):
                conv_id = lock_file.stem
                transcript = base / "brain" / conv_id / ".system_generated" / "logs" / "transcript.jsonl"
                if transcript.is_file():
                    st = transcript.stat()
                    active_conv_ids.append((st.st_mtime, st.st_size, transcript, conv_id))
        except Exception:
            continue

    if not active_conv_ids:
        res = AntigravityStatus(state="idle", active_sessions=0, phase="idle")
        if health:
            health.record_ok((time.perf_counter() - t0) * 1000.0, "idle (0 sessions)")
        return res

    active_conv_ids.sort(key=lambda item: item[0], reverse=True)
    live_session_cnt = sum(1 for mtime, _, _, _ in active_conv_ids if (now - mtime) <= max(active_window_sec * 4.0, 120.0))
    most_recent_mtime, size, transcript_path, conv_id = active_conv_ids[0]
    age = now - most_recent_mtime
    cache_key = str(transcript_path)
    cached = _CACHE.get(cache_key)

    # Short-circuit file read if transcript hasn't changed AND isn't near an age threshold
    if cached and cached[0] == most_recent_mtime and cached[1] == size:
        prev_status = cached[2]
        if prev_status.state == "idle" or (prev_status.state == "approval_needed" and age <= 300.0):
            res = AntigravityStatus(
                state=prev_status.state,
                active_sessions=live_session_cnt,
                current_tool=prev_status.current_tool,
                detail=prev_status.detail,
                phase=prev_status.phase,
            )
            if health:
                health.record_ok((time.perf_counter() - t0) * 1000.0, f"{res.state} ({res.active_sessions} sess)")
            return res

    lines = _read_tail_lines(transcript_path)
    last_entry = None
    for raw in reversed(lines):
        raw = raw.strip()
        if not raw:
            continue
        try:
            last_entry = json.loads(raw)
            break
        except Exception:
            continue

    if not last_entry:
        state = "working" if age <= active_window_sec else "idle"
        res = AntigravityStatus(state=state, active_sessions=live_session_cnt, phase="coding" if state == "working" else "idle")
        _CACHE[cache_key] = (most_recent_mtime, size, res)
        return res

    entry_type = last_entry.get("type", "")
    tool_calls = last_entry.get("tool_calls") or []
    tool_names = [tc.get("name") for tc in tool_calls if isinstance(tc, dict) and tc.get("name")]
    last_tool = tool_names[-1] if tool_names else None

    if "ask_question" in tool_names and age >= 1.5:
        res = AntigravityStatus(
            state="approval_needed",
            active_sessions=max(1, live_session_cnt),
            current_tool="ask_question",
            detail="Waiting for your answer",
            phase="approval",
        )
    elif entry_type == "PLANNER_RESPONSE" and tool_names:
        if age >= approval_stall_sec and age <= 300.0:
            res = AntigravityStatus(
                state="approval_needed",
                active_sessions=max(1, live_session_cnt),
                current_tool=last_tool,
                detail=f"Pending: {last_tool}",
                phase="approval",
            )
        elif age <= active_window_sec:
            res = AntigravityStatus(
                state="working",
                active_sessions=max(1, live_session_cnt),
                current_tool=last_tool,
                detail=f"Running {last_tool}",
                phase=_classify_tool_phase(last_tool),
            )
        else:
            res = AntigravityStatus(state="idle", active_sessions=live_session_cnt, phase="idle")
    elif age <= active_window_sec:
        if entry_type == "PLANNER_RESPONSE" and not tool_names:
            res = AntigravityStatus(state="idle", active_sessions=live_session_cnt, phase="idle")
            if bus and cached and cached[2].state == "working":
                bus.emit(NormalizedEvent("agent.completed", "antigravity", {"session": conv_id[:8]}, priority=64, ttl_sec=5.0))
        else:
            res = AntigravityStatus(
                state="working",
                active_sessions=max(1, live_session_cnt),
                current_tool=last_tool,
                detail="Thinking...",
                phase=_classify_tool_phase(last_tool),
            )
    else:
        res = AntigravityStatus(state="idle", active_sessions=live_session_cnt, phase="idle")

    _CACHE[cache_key] = (most_recent_mtime, size, res)
    if health:
        health.record_ok((time.perf_counter() - t0) * 1000.0, f"{res.state}/{res.phase} ({res.active_sessions} sess)")
    return res
