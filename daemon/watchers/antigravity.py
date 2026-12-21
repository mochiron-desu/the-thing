from __future__ import annotations

import json
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

from daemon.events import CollectorHealth, EventBus, NormalizedEvent


@dataclass
class AntigravityStatus:
    state: str = "idle"  # idle | working | approval_needed
    active_sessions: int = 0
    current_tool: Optional[str] = None
    detail: Optional[str] = None
    phase: str = "idle"  # idle | thinking | reading | coding | executing | testing | approval
    source: str = "antigravity"  # antigravity | codex | freebuff
    last_activity_ts: float = 0.0


AGENT_DISPLAY_NAMES = {
    "antigravity": "Antigravity",
    "codex": "Codex",
    "freebuff": "FreeBuff",
}


def agent_display_name(source: Optional[str]) -> str:
    key = (source or "antigravity").strip().lower()
    return AGENT_DISPLAY_NAMES.get(key, key.title() or "Antigravity")


# Cache transcript tail parse by (path_str -> (mtime, size, List[dict]))
_TAIL_CACHE: Dict[str, Tuple[float, int, List[Dict[str, Any]]]] = {}
_LAST_STATE: Dict[str, str] = {}

_META_TOOLS = {"update_focus", "update_steps", "task_boundary"}
_TOOL_HOLD_SEC = 4.5
_THINKING_WINDOW_SEC = 30.0


def _read_tail_entries(path: Path, max_bytes: int = 24576) -> List[Dict[str, Any]]:
    try:
        st = path.stat()
        key = str(path)
        cached = _TAIL_CACHE.get(key)
        if cached and cached[0] == st.st_mtime and cached[1] == st.st_size:
            return cached[2]

        size = st.st_size
        with path.open("rb") as f:
            if size > max_bytes:
                f.seek(size - max_bytes)
            chunk = f.read().decode("utf-8", errors="replace")
        lines = chunk.splitlines()
        if size > max_bytes and lines:
            lines = lines[1:]

        entries: List[Dict[str, Any]] = []
        for raw in lines:
            raw = raw.strip()
            if not raw:
                continue
            try:
                obj = json.loads(raw)
                if isinstance(obj, dict):
                    entries.append(obj)
            except Exception:
                continue

        _TAIL_CACHE[key] = (st.st_mtime, st.st_size, entries)
        return entries
    except Exception:
        return []


def _classify_tool_phase(tool_name: Optional[str], args: Optional[Dict[str, Any]] = None) -> str:
    if not tool_name:
        return "thinking"
    t = tool_name.lower()
    if "ask" in t:
        return "approval"
    if any(k in t for k in ("write", "edit", "replace")):
        return "coding"
    if any(k in t for k in ("read", "grep", "find", "list", "search", "view")):
        return "reading"
    if "run_command" in t or "command" in t:
        cmd = str((args or {}).get("CommandLine") or "").lower()
        if any(k in cmd for k in ("unittest", "pytest", "gradlew test", "npm test", "cargo test", "go test")):
            return "testing"
        return "executing"
    if t in _META_TOOLS:
        return "thinking"
    return "executing"


def _pick_primary_tool_call(tool_calls: List[Any]) -> Optional[Dict[str, Any]]:
    valid = [tc for tc in tool_calls if isinstance(tc, dict) and tc.get("name")]
    if not valid:
        return None
    non_meta = [tc for tc in valid if str(tc.get("name")).lower() not in _META_TOOLS]
    return non_meta[-1] if non_meta else valid[-1]


def _stall_threshold_for(tc: Optional[Dict[str, Any]], approval_stall_sec: float) -> float:
    if not tc:
        return approval_stall_sec
    args = tc.get("args") if isinstance(tc.get("args"), dict) else {}
    wait_ms = args.get("WaitMsBeforeAsync")
    if isinstance(wait_ms, (int, float)) and wait_ms > 0:
        return max(approval_stall_sec, min(15.0, float(wait_ms) / 1000.0 + 2.5))
    return approval_stall_sec


def _basename(raw_path: Any) -> str:
    if not isinstance(raw_path, str) or not raw_path.strip():
        return ""
    return Path(raw_path.strip()).name


def _friendly_tool_detail(tc: Optional[Dict[str, Any]], fallback_focus: Optional[str] = None) -> str:
    if not tc:
        return fallback_focus or "Thinking..."
    name = str(tc.get("name") or "")
    low = name.lower()
    args = tc.get("args") if isinstance(tc.get("args"), dict) else {}

    if low == "update_focus":
        focus = str(args.get("focus") or "").strip()
        return focus or "Thinking..."
    if low == "update_steps":
        for step in args.get("steps") or []:
            if isinstance(step, dict) and step.get("status") == "in_progress" and step.get("title"):
                return str(step["title"]).strip()
        return fallback_focus or "Planning steps..."

    if any(k in low for k in ("edit", "replace")):
        target = _basename(args.get("Path") or args.get("TargetFile") or args.get("file_path"))
        return f"Editing {target}" if target else "Editing code"
    if "write" in low:
        target = _basename(args.get("Path") or args.get("TargetFile") or args.get("file_path"))
        return f"Writing {target}" if target else "Writing file"
    if "read" in low or "view" in low:
        target = _basename(args.get("Path") or args.get("AbsolutePath") or args.get("file_path"))
        return f"Reading {target}" if target else "Reading files"
    if any(k in low for k in ("grep", "search", "find", "list")):
        q = str(args.get("Query") or args.get("query") or args.get("Pattern") or "").strip()
        if q and len(q) <= 24:
            return f"Searching {q}"
        target = _basename(args.get("SearchPath") or args.get("DirectoryPath") or args.get("Path"))
        return f"Searching {target}" if target else "Searching codebase"
    if "run_command" in low or "command" in low:
        summary = str(args.get("toolSummary") or "").strip()
        if summary:
            return summary[:42]
        cmd = str(args.get("CommandLine") or "").strip()
        if cmd:
            first = cmd.split()[0]
            return f"Running {Path(first).name}"
        return "Running command"
    if "invoke_subagent" in low:
        role = str(args.get("Role") or args.get("TypeName") or "subagent").strip()
        return f"Delegating to {role}"

    return f"Running {name}"


def _extract_recent_focus(entries: List[Dict[str, Any]]) -> Optional[str]:
    for entry in reversed(entries):
        if entry.get("type") == "USER_INPUT":
            break
        for tc in reversed(entry.get("tool_calls") or []):
            if isinstance(tc, dict) and tc.get("name") == "update_focus":
                args = tc.get("args")
                if isinstance(args, dict) and args.get("focus"):
                    return str(args["focus"]).strip()[:48]
    return None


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
        "thinking": "thinking",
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
    seen_transcripts: Set[Path] = set()

    # Collect conv_ids from all presence/*.lock dirs, then locate matching transcripts across all watch_dirs
    conv_ids: Set[str] = set()
    for base in watch_dirs:
        presence_dir = base / "presence"
        if not presence_dir.is_dir():
            continue
        try:
            for lock_file in presence_dir.glob("*.lock"):
                conv_ids.add(lock_file.stem)
        except Exception:
            continue

    for base in watch_dirs:
        brain_dir = base / "brain"
        if not brain_dir.is_dir():
            continue
        for conv_id in conv_ids:
            transcript = brain_dir / conv_id / ".system_generated" / "logs" / "transcript.jsonl"
            if transcript not in seen_transcripts and transcript.is_file():
                try:
                    st = transcript.stat()
                    seen_transcripts.add(transcript)
                    active_conv_ids.append((st.st_mtime, st.st_size, transcript, conv_id))
                except Exception:
                    continue

    if not active_conv_ids:
        res = AntigravityStatus(state="idle", active_sessions=0, phase="idle")
        if health:
            health.record_ok((time.perf_counter() - t0) * 1000.0, "idle (0 sessions)")
        return res

    active_conv_ids.sort(key=lambda item: item[0], reverse=True)
    thinking_window = max(active_window_sec * 3.0, _THINKING_WINDOW_SEC)
    live_session_cnt = sum(1 for mtime, _, _, _ in active_conv_ids if (now - mtime) <= max(thinking_window * 4.0, 120.0))
    most_recent_mtime, _, transcript_path, conv_id = active_conv_ids[0]
    age = max(0.0, now - most_recent_mtime)
    cache_key = str(transcript_path)
    prev_state = _LAST_STATE.get(cache_key, "idle")

    entries = _read_tail_entries(transcript_path)
    if not entries:
        state = "working" if age <= active_window_sec else "idle"
        res = AntigravityStatus(
            state=state,
            active_sessions=live_session_cnt,
            phase="thinking" if state == "working" else "idle",
            last_activity_ts=most_recent_mtime,
        )
        _LAST_STATE[cache_key] = res.state
        return res

    last_entry = entries[-1]
    entry_type = str(last_entry.get("type") or "")
    recent_focus = _extract_recent_focus(entries)

    if entry_type == "PLANNER_RESPONSE":
        tool_calls = [tc for tc in (last_entry.get("tool_calls") or []) if isinstance(tc, dict) and tc.get("name")]
        tool_names = [str(tc.get("name")) for tc in tool_calls]
        primary_tc = _pick_primary_tool_call(tool_calls)
        primary_name = str(primary_tc.get("name")) if primary_tc else None

        if not tool_calls:
            # Final assistant text response -> turn complete
            res = AntigravityStatus(state="idle", active_sessions=live_session_cnt, phase="idle")
            if bus and prev_state == "working" and age <= active_window_sec:
                bus.emit(
                    NormalizedEvent(
                        "agent.completed",
                        "antigravity",
                        {"session": conv_id[:8], "agent": "Antigravity"},
                        priority=64,
                        ttl_sec=5.0,
                    )
                )
        elif "ask_question" in tool_names and age >= 1.5 and age <= 600.0:
            res = AntigravityStatus(
                state="approval_needed",
                active_sessions=max(1, live_session_cnt),
                current_tool="ask_question",
                detail="Waiting for your answer",
                phase="approval",
            )
        elif age >= _stall_threshold_for(primary_tc, approval_stall_sec) and age <= 300.0:
            res = AntigravityStatus(
                state="approval_needed",
                active_sessions=max(1, live_session_cnt),
                current_tool=primary_name,
                detail=f"Pending: {primary_name}",
                phase="approval",
            )
        elif age <= thinking_window:
            res = AntigravityStatus(
                state="working",
                active_sessions=max(1, live_session_cnt),
                current_tool=primary_name,
                detail=_friendly_tool_detail(primary_tc, recent_focus),
                phase=_classify_tool_phase(primary_name, primary_tc.get("args") if primary_tc else None),
            )
        else:
            res = AntigravityStatus(state="idle", active_sessions=live_session_cnt, phase="idle")

    elif entry_type == "GENERIC":
        # Count consecutive GENERIC tool-result rows and locate the parent PLANNER_RESPONSE
        generic_count = 0
        parent_entry: Optional[Dict[str, Any]] = None
        for entry in reversed(entries):
            if entry.get("type") == "GENERIC":
                generic_count += 1
            else:
                parent_entry = entry
                break

        parent_tcs = (
            [tc for tc in (parent_entry.get("tool_calls") or []) if isinstance(tc, dict) and tc.get("name")]
            if parent_entry and parent_entry.get("type") == "PLANNER_RESPONSE"
            else []
        )

        if parent_tcs and generic_count < len(parent_tcs):
            # Parallel/sequential tool batch still in progress: tool #generic_count hasn't returned yet
            pending_tc = parent_tcs[generic_count]
            pending_name = str(pending_tc.get("name"))
            if pending_name == "ask_question" and age >= 1.5 and age <= 600.0:
                res = AntigravityStatus(
                    state="approval_needed",
                    active_sessions=max(1, live_session_cnt),
                    current_tool="ask_question",
                    detail="Waiting for your answer",
                    phase="approval",
                )
            elif age >= _stall_threshold_for(pending_tc, approval_stall_sec) and age <= 300.0:
                res = AntigravityStatus(
                    state="approval_needed",
                    active_sessions=max(1, live_session_cnt),
                    current_tool=pending_name,
                    detail=f"Pending: {pending_name}",
                    phase="approval",
                )
            elif age <= thinking_window:
                res = AntigravityStatus(
                    state="working",
                    active_sessions=max(1, live_session_cnt),
                    current_tool=pending_name,
                    detail=_friendly_tool_detail(pending_tc, recent_focus),
                    phase=_classify_tool_phase(pending_name, pending_tc.get("args")),
                )
            else:
                res = AntigravityStatus(state="idle", active_sessions=live_session_cnt, phase="idle")
        elif age <= _TOOL_HOLD_SEC and parent_tcs:
            # Fast tool (read_file/edit_file) just completed; hold its phase & label briefly so UI & 2nd monitor show it
            primary_tc = _pick_primary_tool_call(parent_tcs)
            primary_name = str(primary_tc.get("name")) if primary_tc else None
            res = AntigravityStatus(
                state="working",
                active_sessions=max(1, live_session_cnt),
                current_tool=primary_name,
                detail=_friendly_tool_detail(primary_tc, recent_focus),
                phase=_classify_tool_phase(primary_name, primary_tc.get("args") if primary_tc else None),
            )
        elif age <= thinking_window:
            # LLM is reasoning over the completed tool results for the next step
            res = AntigravityStatus(
                state="working",
                active_sessions=max(1, live_session_cnt),
                current_tool=None,
                detail=recent_focus or "Thinking...",
                phase="thinking",
            )
        else:
            res = AntigravityStatus(state="idle", active_sessions=live_session_cnt, phase="idle")

    elif age <= thinking_window:
        # e.g. USER_INPUT just landed, LLM is formulating first response
        res = AntigravityStatus(
            state="working",
            active_sessions=max(1, live_session_cnt),
            current_tool=None,
            detail=recent_focus or "Thinking...",
            phase="thinking",
        )
    else:
        res = AntigravityStatus(state="idle", active_sessions=live_session_cnt, phase="idle")

    res.last_activity_ts = most_recent_mtime
    _LAST_STATE[cache_key] = res.state
    if health:
        health.record_ok((time.perf_counter() - t0) * 1000.0, f"{res.state}/{res.phase} ({res.active_sessions} sess)")
    return res
