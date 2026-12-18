from __future__ import annotations

import json
import time
from dataclasses import dataclass
from pathlib import Path
from typing import List, Optional


@dataclass
class AntigravityStatus:
    state: str = "idle"  # idle | working | approval_needed
    active_sessions: int = 0
    current_tool: Optional[str] = None
    detail: Optional[str] = None


def _read_tail_lines(path: Path, max_bytes: int = 16384) -> List[str]:
    try:
        size = path.stat().st_size
        with path.open("rb") as f:
            if size > max_bytes:
                f.seek(size - max_bytes)
            chunk = f.read().decode("utf-8", errors="replace")
        lines = chunk.splitlines()
        if size > max_bytes and lines:
            lines = lines[1:]  # drop partial first line
        return lines
    except Exception:
        return []


def inspect_antigravity(
    watch_dirs: List[Path],
    active_window_sec: float = 8.0,
    approval_stall_sec: float = 6.0,
) -> AntigravityStatus:
    now = time.time()
    active_conv_ids: List[tuple[float, Path, str]] = []

    for base in watch_dirs:
        presence_dir = base / "presence"
        if not presence_dir.is_dir():
            continue
        try:
            for lock_file in presence_dir.glob("*.lock"):
                conv_id = lock_file.stem
                transcript = base / "brain" / conv_id / ".system_generated" / "logs" / "transcript.jsonl"
                if transcript.is_file():
                    mtime = transcript.stat().st_mtime
                    active_conv_ids.append((mtime, transcript, conv_id))
        except Exception:
            continue

    if not active_conv_ids:
        return AntigravityStatus(state="idle", active_sessions=0)

    # Sort by most recently updated transcript
    active_conv_ids.sort(key=lambda item: item[0], reverse=True)
    most_recent_mtime, transcript_path, _ = active_conv_ids[0]
    age = now - most_recent_mtime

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
        return AntigravityStatus(state=state, active_sessions=len(active_conv_ids))

    entry_type = last_entry.get("type", "")
    tool_calls = last_entry.get("tool_calls") or []
    tool_names = [tc.get("name") for tc in tool_calls if isinstance(tc, dict) and tc.get("name")]

    # Heuristic 1: Explicit ask_question waiting for user input
    if "ask_question" in tool_names and age >= 1.5:
        return AntigravityStatus(
            state="approval_needed",
            active_sessions=len(active_conv_ids),
            current_tool="ask_question",
            detail="Waiting for your answer",
        )

    # Heuristic 2: Model emitted tool calls and stalled waiting for approval/execution
    if entry_type == "PLANNER_RESPONSE" and tool_names:
        if age >= approval_stall_sec and age <= 300.0:
            return AntigravityStatus(
                state="approval_needed",
                active_sessions=len(active_conv_ids),
                current_tool=tool_names[-1],
                detail=f"Pending: {tool_names[-1]}",
            )
        if age <= active_window_sec:
            return AntigravityStatus(
                state="working",
                active_sessions=len(active_conv_ids),
                current_tool=tool_names[-1],
                detail=f"Running {tool_names[-1]}",
            )

    # Heuristic 3: Recent tool output or user input -> agent is actively working
    if age <= active_window_sec:
        if entry_type == "PLANNER_RESPONSE" and not tool_names:
            # Final text response just landed
            return AntigravityStatus(state="idle", active_sessions=len(active_conv_ids))
        return AntigravityStatus(
            state="working",
            active_sessions=len(active_conv_ids),
            current_tool=tool_names[-1] if tool_names else None,
            detail="Thinking...",
        )

    return AntigravityStatus(state="idle", active_sessions=len(active_conv_ids))
