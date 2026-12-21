from __future__ import annotations

import json
import re
import sqlite3
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.watchers.antigravity import AntigravityStatus

# Shared tuning (matches Antigravity watcher behavior for a consistent UI feel)
_TOOL_HOLD_SEC = 4.5
_THINKING_WINDOW_SEC = 30.0
_PENDING_MAX_SEC = 300.0
_ROLLOUT_TAIL_BYTES = 65536
_SCAN_TTL_SEC = 2.0
_DB_GLOB_TTL_SEC = 5.0

# Caches (all keyed by path so 1s polling stays cheap and deterministic in tests)
_TAIL_CACHE: Dict[str, Tuple[float, int, List[Dict[str, Any]]]] = {}
_ROLLOUT_SCAN_CACHE: Dict[str, Tuple[float, Optional[Path]]] = {}
_DB_FILES_CACHE: Dict[str, Tuple[float, List[Path]]] = {}
_DB_ROWS_CACHE: Dict[str, Tuple[float, int, List[Tuple[Any, ...]]]] = {}
_OPS_LIST_CACHE: Dict[str, Tuple[int, List[Tuple[str, float, int]]]] = {}
_OPS_JSON_CACHE: Dict[str, Tuple[float, int, Optional[Dict[str, Any]]]] = {}
_LAST_STATE: Dict[str, str] = {}

_TEST_KEYWORDS = (
    "unittest",
    "pytest",
    "gradlew test",
    "gradlew :app:test",
    "npm test",
    "npm run test",
    "cargo test",
    "go test",
    "jest",
    "vitest",
)


# ---------------------------------------------------------------------------
# Codex rollout JSONL
# ---------------------------------------------------------------------------

def _read_rollout_tail(path: Path, max_bytes: int = _ROLLOUT_TAIL_BYTES) -> List[Dict[str, Any]]:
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


def _find_newest_rollout(sessions_dir: Path, now: float) -> Optional[Path]:
    key = str(sessions_dir)
    cached = _ROLLOUT_SCAN_CACHE.get(key)
    if cached and (now - cached[0]) < _SCAN_TTL_SEC:
        return cached[1]
    newest_path: Optional[Path] = None
    newest_mtime = -1.0
    try:
        for path in sessions_dir.glob("*/*/*/rollout-*.jsonl"):
            try:
                mtime = path.stat().st_mtime
            except Exception:
                continue
            if mtime > newest_mtime:
                newest_mtime = mtime
                newest_path = path
    except Exception:
        newest_path = None
    _ROLLOUT_SCAN_CACHE[key] = (now, newest_path)
    return newest_path


def _extract_exec_cmd(raw: str) -> str:
    m = re.search(r'exec_command\(\{.*?cmd\s*:\s*("(?:[^"\\]|\\.)*")', raw, re.S)
    if not m:
        return ""
    try:
        val = json.loads(m.group(1))
        return val if isinstance(val, str) else ""
    except Exception:
        return m.group(1).strip('"')


def _extract_patch_path(raw: str) -> str:
    m = re.search(r"\*\*\* (?:Update|Add) File:\s*([^\n]+)", raw)
    if not m:
        return ""
    return Path(m.group(1).strip()).name


def _command_phase_detail(cmd: str) -> Tuple[str, str]:
    low = cmd.lower()
    if any(k in low for k in _TEST_KEYWORDS):
        phase = "testing"
    elif "apply_patch" in low or "sed -i" in low:
        phase = "coding"
    else:
        phase = "executing"
    token = cmd.strip().split()[0] if cmd.strip() else "command"
    base = Path(token).name if "/" in token else token
    return phase, f"Running {base}"[:48]


def _codex_call_info(payload: Dict[str, Any]) -> Tuple[Optional[str], str, str]:
    name = str(payload.get("name") or "")
    low = name.lower()
    if low == "apply_patch" or "patch" in low:
        raw = str(payload.get("input") or payload.get("arguments") or "")
        target = _extract_patch_path(raw)
        return name, "coding", f"Editing {target}" if target else "Editing files"
    if low == "exec":
        raw = str(payload.get("input") or payload.get("arguments") or "")
        cmd = _extract_exec_cmd(raw)
        if cmd:
            phase, detail = _command_phase_detail(cmd)
            return name, phase, detail
        return name, "executing", "Running command"
    if "request_user_input" in low or "ask" in low:
        return name, "approval", "Waiting for your input"
    if "wait" in low:
        return name, "thinking", "Thinking..."
    return name, "executing", f"Running {name}" if name else "Working"


def _reasoning_detail(payload: Dict[str, Any]) -> str:
    summary = payload.get("summary")
    if isinstance(summary, list):
        for item in summary:
            if isinstance(item, dict):
                text = str(item.get("text") or "").strip()
                if text:
                    return text[:48]
    return "Thinking..."


def _find_call(entries: List[Dict[str, Any]], call_id: Any) -> Optional[Dict[str, Any]]:
    if not call_id:
        return None
    for entry in reversed(entries):
        if entry.get("type") != "response_item":
            continue
        payload = entry.get("payload")
        if not isinstance(payload, dict):
            continue
        if payload.get("type") in ("custom_tool_call", "function_call") and payload.get("call_id") == call_id:
            return payload
    return None


def inspect_codex(
    sessions_dir: Path,
    active_window_sec: float = 8.0,
    approval_stall_sec: float = 6.0,
    bus: Optional[EventBus] = None,
    health: Optional[CollectorHealth] = None,
    now: Optional[float] = None,
) -> AntigravityStatus:
    t0 = time.perf_counter()
    ts_now = time.time() if now is None else now
    key_prefix = "codex"
    try:
        newest = _find_newest_rollout(sessions_dir, ts_now)
        if newest is None:
            res = AntigravityStatus(source="codex")
            _LAST_STATE[key_prefix] = res.state
            if health:
                health.record_ok((time.perf_counter() - t0) * 1000.0, "idle (no sessions)")
            return res

        try:
            mtime = newest.stat().st_mtime
        except Exception:
            mtime = 0.0
        age = max(0.0, ts_now - mtime)
        entries = _read_rollout_tail(newest)
        cache_key = str(newest)
        prev_state = _LAST_STATE.get(cache_key, "idle")
        session_short = newest.stem[-8:]

        if not entries:
            state = "working" if age <= active_window_sec else "idle"
            res = AntigravityStatus(
                state=state,
                active_sessions=1 if state == "working" else 0,
                detail="Thinking..." if state == "working" else None,
                phase="thinking" if state == "working" else "idle",
                source="codex",
                last_activity_ts=mtime,
            )
            _LAST_STATE[cache_key] = res.state
            if health:
                health.record_ok((time.perf_counter() - t0) * 1000.0, f"{res.state}/{res.phase} (no entries)")
            return res

        anchor_kind = ""
        anchor_payload: Optional[Dict[str, Any]] = None
        thinking_detail = "Thinking..."

        for idx in range(len(entries) - 1, -1, -1):
            entry = entries[idx]
            etype = entry.get("type")
            payload = entry.get("payload") if isinstance(entry.get("payload"), dict) else {}
            if etype == "event_msg":
                pt = payload.get("type")
                if pt in ("task_complete", "turn_aborted"):
                    anchor_kind = "idle"
                    break
                if pt == "task_started":
                    anchor_kind = "thinking"
                    break
                continue
            if etype != "response_item":
                continue
            pt = payload.get("type")
            if pt == "message":
                role = payload.get("role")
                if role == "assistant":
                    if payload.get("phase") == "final_answer":
                        anchor_kind = "idle"
                        break
                    anchor_kind = "thinking"
                    break
                if role == "user":
                    anchor_kind = "thinking"
                    break
                continue
            if pt == "reasoning":
                anchor_kind = "thinking"
                thinking_detail = _reasoning_detail(payload)
                break
            if pt in ("custom_tool_call", "function_call"):
                anchor_kind = "pending"
                anchor_payload = payload
                break
            if pt in ("custom_tool_call_output", "function_call_output"):
                anchor_kind = "tool_hold"
                anchor_payload = _find_call(entries[:idx], payload.get("call_id"))
                break

        thinking_window = max(active_window_sec * 3.0, _THINKING_WINDOW_SEC)

        if anchor_kind == "idle":
            res = AntigravityStatus(state="idle", source="codex", last_activity_ts=mtime)
            if bus and prev_state == "working" and age <= active_window_sec:
                bus.emit(
                    NormalizedEvent(
                        "agent.completed",
                        "codex",
                        {"session": session_short, "agent": "Codex"},
                        priority=64,
                        ttl_sec=5.0,
                    )
                )
        elif anchor_kind == "pending" and anchor_payload is not None:
            name, phase, detail = _codex_call_info(anchor_payload)
            low_name = (name or "").lower()
            if ("request_user_input" in low_name or "ask" in low_name) and 1.5 <= age <= 600.0:
                res = AntigravityStatus(
                    state="approval_needed",
                    active_sessions=1,
                    current_tool=name,
                    detail=detail,
                    phase="approval",
                    source="codex",
                    last_activity_ts=mtime,
                )
            elif age <= _PENDING_MAX_SEC:
                res = AntigravityStatus(
                    state="working",
                    active_sessions=1,
                    current_tool=name,
                    detail=detail,
                    phase=phase,
                    source="codex",
                    last_activity_ts=mtime,
                )
            else:
                res = AntigravityStatus(state="idle", source="codex", last_activity_ts=mtime)
        elif anchor_kind == "tool_hold":
            if anchor_payload is None:
                if age <= thinking_window:
                    res = AntigravityStatus(
                        state="working",
                        active_sessions=1,
                        detail="Thinking...",
                        phase="thinking",
                        source="codex",
                        last_activity_ts=mtime,
                    )
                else:
                    res = AntigravityStatus(state="idle", source="codex", last_activity_ts=mtime)
            elif age <= _TOOL_HOLD_SEC:
                name, phase, detail = _codex_call_info(anchor_payload)
                res = AntigravityStatus(
                    state="working",
                    active_sessions=1,
                    current_tool=name,
                    detail=detail,
                    phase=phase,
                    source="codex",
                    last_activity_ts=mtime,
                )
            elif age <= thinking_window:
                res = AntigravityStatus(
                    state="working",
                    active_sessions=1,
                    detail="Thinking...",
                    phase="thinking",
                    source="codex",
                    last_activity_ts=mtime,
                )
            else:
                res = AntigravityStatus(state="idle", source="codex", last_activity_ts=mtime)
        elif anchor_kind == "thinking":
            if age <= thinking_window:
                res = AntigravityStatus(
                    state="working",
                    active_sessions=1,
                    detail=thinking_detail,
                    phase="thinking",
                    source="codex",
                    last_activity_ts=mtime,
                )
            else:
                res = AntigravityStatus(state="idle", source="codex", last_activity_ts=mtime)
        else:
            state = "working" if age <= active_window_sec else "idle"
            res = AntigravityStatus(
                state=state,
                active_sessions=1 if state == "working" else 0,
                detail="Thinking..." if state == "working" else None,
                phase="thinking" if state == "working" else "idle",
                source="codex",
                last_activity_ts=mtime,
            )

        _LAST_STATE[cache_key] = res.state
        if health:
            health.record_ok((time.perf_counter() - t0) * 1000.0, f"{res.state}/{res.phase}")
        return res
    except Exception as exc:
        if health:
            health.record_error(str(exc))
        return AntigravityStatus(source="codex")


# ---------------------------------------------------------------------------
# FreeBuff: SQLite thread state + device-operations cache
# ---------------------------------------------------------------------------

def _freebuff_db_files(desktop_dir: Path, now: float) -> List[Path]:
    key = str(desktop_dir)
    cached = _DB_FILES_CACHE.get(key)
    if cached and (now - cached[0]) < _DB_GLOB_TTL_SEC:
        return cached[1]
    files: List[Path] = []
    try:
        for p in desktop_dir.glob("projects/*/desktop-v2.db"):
            if p.is_file():
                files.append(p)
    except Exception:
        files = []
    _DB_FILES_CACHE[key] = (now, files)
    return files


def _query_freebuff_threads(db_path: Path) -> List[Tuple[Any, ...]]:
    try:
        st = db_path.stat()
    except Exception:
        return []
    key = str(db_path)
    cached = _DB_ROWS_CACHE.get(key)
    if cached and cached[0] == st.st_mtime and cached[1] == st.st_size:
        return cached[2]
    rows: List[Tuple[Any, ...]] = []
    try:
        conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True, timeout=0.2)
        try:
            cur = conn.execute(
                "SELECT id, status, turn_state, attention_reason, title, last_prompt_at, "
                "last_turn_finished_at FROM threads WHERE status = 'open'"
            )
            rows = [tuple(r) for r in cur.fetchall()]
        finally:
            conn.close()
    except Exception:
        rows = []
    _DB_ROWS_CACHE[key] = (st.st_mtime, st.st_size, rows)
    return rows


def _ops_dir_entries(ops_dir: Path) -> List[Tuple[str, float, int]]:
    try:
        dstat = ops_dir.stat()
    except Exception:
        return []
    key = str(ops_dir)
    cached = _OPS_LIST_CACHE.get(key)
    if cached and cached[0] == dstat.st_mtime_ns:
        return cached[1]
    out: List[Tuple[str, float, int]] = []
    try:
        for entry in ops_dir.iterdir():
            if not entry.is_file():
                continue
            if not (entry.name.endswith(".json") or entry.name.endswith(".started")):
                continue
            try:
                st = entry.stat()
                out.append((entry.name, st.st_mtime, st.st_size))
            except Exception:
                continue
    except Exception:
        out = []
    _OPS_LIST_CACHE[key] = (dstat.st_mtime_ns, out)
    return out


def _read_ops_command(path: Path, mtime: float, size: int) -> str:
    key = str(path)
    cached = _OPS_JSON_CACHE.get(key)
    if cached and cached[0] == mtime and cached[1] == size:
        data = cached[2]
    else:
        data = None
        try:
            raw = json.loads(path.read_text(encoding="utf-8", errors="replace"))
            if isinstance(raw, dict):
                data = raw
        except Exception:
            data = None
        _OPS_JSON_CACHE[key] = (mtime, size, data)
    if not isinstance(data, dict):
        return ""
    vals = data.get("value")
    if isinstance(vals, list):
        for item in vals:
            if isinstance(item, dict):
                inner = item.get("value")
                if isinstance(inner, dict):
                    cmd = inner.get("command")
                    if isinstance(cmd, str) and cmd.strip():
                        return cmd.strip()
    return ""


def inspect_freebuff(
    desktop_dir: Path,
    active_window_sec: float = 8.0,
    approval_stall_sec: float = 6.0,
    bus: Optional[EventBus] = None,
    health: Optional[CollectorHealth] = None,
    now: Optional[float] = None,
) -> AntigravityStatus:
    t0 = time.perf_counter()
    ts_now = time.time() if now is None else now
    try:
        _ = approval_stall_sec  # reserved for future stall thresholds
        # 1. Device operations (live per-tool-op files)
        ops_dir = desktop_dir / "state.json.device-operations"
        entries = _ops_dir_entries(ops_dir)
        json_stems = {name[:-5] for name, _, _ in entries if name.endswith(".json")}
        started_stems = {name[:-8] for name, _, _ in entries if name.endswith(".started")}
        running_stems = started_stems - json_stems

        newest_mtime = 0.0
        newest_name = ""
        for name, mtime, _ in entries:
            if mtime > newest_mtime:
                newest_mtime = mtime
                newest_name = name
        running_mtime = 0.0
        running_stem = ""
        for name, mtime, _ in entries:
            if name.endswith(".started") and (name[:-8] in running_stems) and mtime > running_mtime:
                running_mtime = mtime
                running_stem = name[:-8]

        ops_age = max(0.0, ts_now - newest_mtime) if newest_mtime > 0 else float("inf")
        running_active = bool(running_stem) and (ts_now - running_mtime) <= _PENDING_MAX_SEC
        running_age = max(0.0, ts_now - running_mtime) if running_mtime > 0 else float("inf")

        ops_state = "idle"
        ops_phase = "idle"
        ops_detail: Optional[str] = None
        ops_tool: Optional[str] = None
        if running_active:
            ops_state = "working"
            ops_phase = "executing"
            ops_detail = "Running command"
            ops_tool = "run_command"
            # If a JSON result exists for another nearby op, use its command hint only when fresh.
        elif newest_mtime > 0 and ops_age <= _TOOL_HOLD_SEC:
            ops_state = "working"
            ops_phase = "executing"
            ops_detail = "Running command"
            ops_tool = "run_command"
            if newest_name.endswith(".json"):
                cmd = _read_ops_command(ops_dir / newest_name, newest_mtime, next((s for n, _, s in entries if n == newest_name), 0))
                if cmd:
                    ops_phase, ops_detail = _command_phase_detail(cmd)
        elif newest_mtime > 0 and ops_age <= max(active_window_sec * 3.0, _THINKING_WINDOW_SEC):
            ops_state = "working"
            ops_phase = "thinking"
            ops_detail = "Thinking..."
            ops_tool = None

        # 2. SQLite thread state (open threads running / waiting for attention)
        db_working = 0
        db_approval = 0
        db_detail: Optional[str] = None
        db_tool: Optional[str] = None
        db_approval_detail: Optional[str] = None
        db_approval_tool: Optional[str] = None
        db_activity_ts = 0.0
        for db_path in _freebuff_db_files(desktop_dir, ts_now):
            for row in _query_freebuff_threads(db_path):
                _, status, turn_state, attention_reason, title, last_prompt_at, last_finished_at = row
                if status != "open":
                    continue
                for raw_ts in (last_prompt_at, last_finished_at):
                    if isinstance(raw_ts, (int, float)) and raw_ts > 0:
                        sec = float(raw_ts) / 1000.0 if float(raw_ts) > 1e11 else float(raw_ts)
                        if sec > db_activity_ts:
                            db_activity_ts = sec
                if attention_reason:
                    db_approval += 1
                    if db_approval_detail is None:
                        db_approval_detail = "Waiting for your input"
                        db_approval_tool = "request_user_input"
                elif str(turn_state or "").lower() == "running":
                    db_working += 1
                    if db_detail is None:
                        label = str(title or "").strip()
                        db_detail = f"Working on {label}"[:48] if label else "Working..."
                        db_tool = "freebuff_thread"

        active_sessions = db_working + db_approval + (1 if ops_state == "working" else 0)
        last_activity_ts = max(newest_mtime, db_activity_ts)

        if db_approval > 0:
            res = AntigravityStatus(
                state="approval_needed",
                active_sessions=max(1, active_sessions),
                current_tool=db_approval_tool,
                detail=db_approval_detail or "Waiting for your input",
                phase="approval",
                source="freebuff",
                last_activity_ts=last_activity_ts,
            )
        elif ops_state == "working":
            res = AntigravityStatus(
                state="working",
                active_sessions=max(1, active_sessions),
                current_tool=ops_tool,
                detail=ops_detail,
                phase=ops_phase,
                source="freebuff",
                last_activity_ts=last_activity_ts,
            )
        elif db_working > 0:
            res = AntigravityStatus(
                state="working",
                active_sessions=max(1, active_sessions),
                current_tool=db_tool,
                detail=db_detail or "Working...",
                phase="thinking",
                source="freebuff",
                last_activity_ts=last_activity_ts,
            )
        else:
            res = AntigravityStatus(
                state="idle",
                active_sessions=active_sessions,
                source="freebuff",
                last_activity_ts=last_activity_ts,
            )

        cache_key = "freebuff"
        prev_state = _LAST_STATE.get(cache_key, "idle")
        _LAST_STATE[cache_key] = res.state
        if bus and prev_state == "working" and res.state == "idle" and newest_mtime > 0 and ops_age <= active_window_sec:
            bus.emit(
                NormalizedEvent(
                    "agent.completed",
                    "freebuff",
                    {"session": "freebuff", "agent": "FreeBuff"},
                    priority=64,
                    ttl_sec=5.0,
                )
            )
        if health:
            health.record_ok((time.perf_counter() - t0) * 1000.0, f"{res.state}/{res.phase}")
        return res
    except Exception as exc:
        if health:
            health.record_error(str(exc))
        return AntigravityStatus(source="freebuff")


# ---------------------------------------------------------------------------
# Merge
# ---------------------------------------------------------------------------

_STATE_RANK = {"approval_needed": 3, "working": 2, "idle": 1}


def merge_agent_statuses(statuses: List[Optional[AntigravityStatus]]) -> AntigravityStatus:
    """Merge multiple agent statuses into one shared status.

    Priority: approval_needed > working (latest activity wins ties) > idle.
    active_sessions is summed; the winning status supplies the source, tool,
    detail, and phase.
    """
    vals = [s for s in statuses if s is not None]
    if not vals:
        return AntigravityStatus()

    def rank(s: AntigravityStatus) -> Tuple[int, float]:
        return (_STATE_RANK.get(s.state, 1), float(s.last_activity_ts or 0.0))

    winner = max(vals, key=rank)
    total_sessions = sum(int(s.active_sessions or 0) for s in vals)

    if winner.state == "idle":
        return AntigravityStatus(
            state="idle",
            active_sessions=total_sessions,
            current_tool=None,
            detail=None,
            phase="idle",
            source=winner.source,
            last_activity_ts=winner.last_activity_ts,
        )

    return AntigravityStatus(
        state=winner.state,
        active_sessions=total_sessions,
        current_tool=winner.current_tool,
        detail=winner.detail,
        phase=winner.phase,
        source=winner.source,
        last_activity_ts=winner.last_activity_ts,
    )
