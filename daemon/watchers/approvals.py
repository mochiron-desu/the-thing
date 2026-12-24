from __future__ import annotations

import asyncio
import json
import logging
import os
import stat
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

from daemon.events import CollectorHealth

log = logging.getLogger("the_thing.approvals")

DEFAULT_PORT = 27192

HOOK_ENDPOINTS = {
    "codex": "/api/hooks/codex/permission",
    "claude": "/api/hooks/claude/permission",
    "antigravity": "/api/hooks/antigravity/permission",
}

ANTIGRAVITY_HOOK_KEY = "thething-approvals"
ANTIGRAVITY_MATCHER = "ask_question|ask_permission"
# Antigravity PreToolUse fires on every matched tool, even ones it would auto-approve.
# Only intercept tools where the agent asks the user something.
ANTIGRAVITY_ASK_TOOLS = {"ask_question", "ask_permission"}

# Tools that only read. Everything else (shell, edits, MCP, unknown tools) asks for a second tap.
_SAFE_TOOLS = {
    "read",
    "read file",
    "read_file",
    "view_file",
    "glob",
    "grep",
    "ls",
    "list",
    "list_dir",
    "websearch",
    "web search",
    "webfetch",
    "web fetch",
}

ALLOWED_DECISIONS = {"allow", "deny", "always"}


@dataclass
class PendingApproval:
    id: str
    source: str
    project: str
    cwd: str
    tool: str
    detail: str
    created_at: float
    expires_at: float
    high_risk: bool
    future: asyncio.Future[str] = field(repr=False, default=None)  # type: ignore[assignment]

    def to_public(self, now: Optional[float] = None) -> Dict[str, Any]:
        ts = time.time() if now is None else now
        return {
            "id": self.id,
            "source": self.source,
            "project": self.project,
            "tool": self.tool,
            "detail": self.detail[:280],
            "high_risk": self.high_risk,
            "created_at": round(self.created_at, 2),
            "expires_at": round(self.expires_at, 2),
            "remaining_sec": round(max(0.0, self.expires_at - ts), 1),
        }


def _str(value: Any, default: str = "") -> str:
    return value if isinstance(value, str) else default


def _first_str(*values: Any) -> str:
    for v in values:
        if isinstance(v, str) and v.strip():
            return v.strip()
    return ""


def _tool_detail(tool: str, tool_input: Dict[str, Any]) -> str:
    low = tool.lower()
    if low in ("bash", "run_command", "shell", "command"):
        cmd = _first_str(tool_input.get("command"), tool_input.get("CommandLine"))
        return cmd or tool
    if low in ("write", "write_file", "edit", "edit_file", "multiedit", "read", "read_file", "notebookedit"):
        path = _first_str(
            tool_input.get("file_path"),
            tool_input.get("path"),
            tool_input.get("Path"),
            tool_input.get("notebook_path"),
        )
        return path or tool
    if low in ("webfetch", "web_fetch"):
        return _first_str(tool_input.get("url")) or tool
    if low == "websearch":
        return _first_str(tool_input.get("query")) or tool
    if low in ("ask_question", "ask_permission"):
        q = tool_input.get("questions")
        if isinstance(q, str):
            return q
        return tool
    if low.startswith("mcp__") or low == "call_mcp_tool":
        if low.startswith("mcp__"):
            return tool.replace("__", " ")[5:][:120]
        server = _first_str(tool_input.get("ServerName"), "mcp")
        name = _first_str(tool_input.get("ToolName"), "tool")
        return f"{server} {name}"
    # Generic fallback: show a short JSON preview, never huge payloads.
    if tool_input:
        try:
            preview = json.dumps(tool_input, ensure_ascii=False, separators=(",", ":"))
        except Exception:
            preview = ""
        if preview:
            return preview[:160]
    return tool


def _is_high_risk(tool: str) -> bool:
    low = tool.strip().lower()
    if low.startswith("read") or low in _SAFE_TOOLS:
        return False
    return True


def normalize_hook_request(source: str, data: Dict[str, Any]) -> Optional[Dict[str, Any]]:
    """Turn a Codex/Claude PermissionRequest or Antigravity PreToolUse payload into one shape."""
    if not isinstance(data, dict):
        return None
    src = source.strip().lower()
    if src == "antigravity":
        if data.get("hookEventName") not in (None, "PreToolUse"):
            return None
        tool_call = data.get("toolCall")
        if not isinstance(tool_call, dict):
            return None
        raw_name = _str(tool_call.get("name"))
        if raw_name not in ANTIGRAVITY_ASK_TOOLS:
            # Normal tool calls and file edits follow Antigravity's own permission rules.
            return None
        args = tool_call.get("args") if isinstance(tool_call.get("args"), dict) else {}
        cwd = _first_str(data.get("cwd"))
        if not cwd and isinstance(data.get("workspacePaths"), list):
            cwd = _first_str(*(data.get("workspacePaths") or []))
        tool = raw_name
        if raw_name == "ask_question":
            questions = args.get("questions")
            if isinstance(questions, list):
                texts = [
                    _first_str(q.get("question"))
                    for q in questions
                    if isinstance(q, dict)
                ]
                detail = " ".join(t for t in texts if t)
                args = {"questions": detail or questions}
        cwd = cwd or ""
    else:
        tool = _first_str(data.get("tool_name"), data.get("tool"))
        if not tool:
            return None
        tool_input = data.get("tool_input")
        args = tool_input if isinstance(tool_input, dict) else {}
        cwd = _first_str(data.get("cwd"))
    project = Path(cwd.rstrip("/")).name if cwd else "workspace"
    return {
        "source": src,
        "tool": tool,
        "detail": _tool_detail(tool, args),
        "project": project,
        "cwd": cwd[:1000],
        "high_risk": _is_high_risk(tool),
    }


def format_hook_response(source: str, decision: Optional[str]) -> Optional[Dict[str, Any]]:
    """The JSON a hook prints. None means fail open (no decision)."""
    if decision not in ALLOWED_DECISIONS:
        return None
    src = source.strip().lower()
    if src == "antigravity":
        if decision in ("allow", "always"):
            return {"decision": "auto_approve"}
        return {"decision": "deny", "reason": "Denied from The Thing panel."}
    if decision in ("allow", "always"):
        return {
            "hookSpecificOutput": {
                "hookEventName": "PermissionRequest",
                "decision": {"behavior": "allow"},
            }
        }
    return {
        "hookSpecificOutput": {
            "hookEventName": "PermissionRequest",
            "decision": {"behavior": "deny", "message": "Denied from The Thing panel."},
        }
    }


class ApprovalStore:
    """Holds permission prompts waiting for an answer from the phone.

    Hooks block on the HTTP endpoint this store backs. If no phone is connected, the
    store is disabled, the card cap is reached, or nobody answers in time, the request
    returns None and the hook fails open to the agent's own prompt.
    """

    def __init__(
        self,
        timeout_sec: float = 120.0,
        max_pending: int = 8,
        enabled: bool = True,
        has_phone: Optional[Callable[[], bool]] = None,
    ) -> None:
        self.timeout_sec = max(10.0, min(3600.0, float(timeout_sec)))
        self.max_pending = max(1, int(max_pending))
        self.enabled = bool(enabled)
        self.has_phone = has_phone or (lambda: False)
        self._pending: Dict[str, PendingApproval] = {}

    def _cleanup(self, now: Optional[float] = None) -> None:
        ts = time.time() if now is None else now
        for aid, item in list(self._pending.items()):
            if ts >= item.expires_at:
                if not item.future.done():
                    item.future.set_result(None)  # type: ignore[union-attr]
                self._pending.pop(aid, None)

    def snapshot(self, now: Optional[float] = None) -> List[Dict[str, Any]]:
        self._cleanup(now)
        ts = time.time() if now is None else now
        items = sorted(self._pending.values(), key=lambda p: p.created_at)
        return [p.to_public(ts) for p in items]

    def pending_count(self) -> int:
        self._cleanup()
        return len(self._pending)

    def decide(self, approval_id: str, decision: str) -> bool:
        self._cleanup()
        item = self._pending.get(approval_id)
        if item is None:
            return False
        if decision not in ALLOWED_DECISIONS:
            return False
        if not item.future.done():
            item.future.set_result(decision)  # type: ignore[union-attr]
        self._pending.pop(approval_id, None)
        log.info("Approval %s (%s) -> %s", approval_id, item.source, decision)
        return True

    def withdraw_source(self, source: str, project: Optional[str] = None) -> int:
        """Resolve pending cards for a source (e.g. a hook saw the tool continue elsewhere)."""
        self._cleanup()
        dropped = 0
        for aid, item in list(self._pending.items()):
            if item.source != source:
                continue
            if project is not None and item.project != project:
                continue
            if not item.future.done():
                item.future.set_result(None)  # type: ignore[union-attr]
            self._pending.pop(aid, None)
            dropped += 1
        return dropped

    async def ask(
        self,
        *,
        source: str,
        tool: str,
        detail: str,
        project: str,
        cwd: str,
        high_risk: bool,
        now: Optional[float] = None,
        timeout_sec: Optional[float] = None,
    ) -> Optional[str]:
        if not self.enabled:
            return None
        self._cleanup(now)
        if not self.has_phone():
            return None
        if len(self._pending) >= self.max_pending:
            return None
        ts = time.time() if now is None else now
        ttl = self.timeout_sec if timeout_sec is None else max(10.0, min(3600.0, float(timeout_sec)))
        loop = asyncio.get_running_loop()
        item = PendingApproval(
            id=uuid.uuid4().hex[:10],
            source=source,
            project=project,
            cwd=cwd,
            tool=tool,
            detail=detail,
            created_at=ts,
            expires_at=ts + ttl,
            high_risk=high_risk,
            future=loop.create_future(),
        )
        self._pending[item.id] = item
        log.info("Approval requested: %s / %s (%s)", source, tool, item.id)
        try:
            decision = await asyncio.wait_for(item.future, timeout=max(0.1, item.expires_at - time.time()))
        except asyncio.TimeoutError:
            decision = None
        finally:
            self._pending.pop(item.id, None)
        if decision not in ALLOWED_DECISIONS:
            return None
        return decision

    async def handle_hook(self, source: str, data: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        req = normalize_hook_request(source, data)
        if req is None:
            return None
        decision = await self.ask(
            source=req["source"],
            tool=req["tool"],
            detail=req["detail"],
            project=req["project"],
            cwd=req["cwd"],
            high_risk=req["high_risk"],
        )
        return format_hook_response(source, decision)


# ---------------------------------------------------------------------------
# Local hook HTTP server
# ---------------------------------------------------------------------------

class ApprovalHookServer:
    """Small loopback HTTP endpoint that agent hooks POST permission requests to."""

    def __init__(
        self,
        store: ApprovalStore,
        host: str = "127.0.0.1",
        port: int = DEFAULT_PORT,
        health: Optional[CollectorHealth] = None,
    ) -> None:
        self.store = store
        self.host = host
        self.port = int(port)
        self.health = health
        self._server: Optional[asyncio.AbstractServer] = None
        self._by_endpoint = {v: k for k, v in HOOK_ENDPOINTS.items()}

    def start(self) -> None:
        if self._server is None:
            asyncio.create_task(self._start())

    async def stop(self) -> None:
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()
            self._server = None

    async def _start(self) -> None:
        try:
            self._server = await asyncio.start_server(self._handle_client, self.host, self.port)
            log.info("Approval hook listener active on http://%s:%d", self.host, self.port)
            if self.health:
                self.health.record_ok(0.1, f"http://{self.host}:{self.port}")
        except Exception as exc:
            log.warning("Approval hook HTTP failed to start: %s", exc)
            if self.health:
                self.health.record_error(str(exc))

    async def _handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            raw_head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5.0)
            if len(raw_head) > 8192:
                await self._write(writer, 431, "")
                return
            lines = raw_head.decode("latin-1", errors="replace").split("\r\n")
            parts = lines[0].split(" ")
            if len(parts) < 2:
                await self._write(writer, 400, "")
                return
            method, path = parts[0].upper(), parts[1].split("?", 1)[0]
            headers: Dict[str, str] = {}
            for line in lines[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()
            try:
                content_len = max(0, int(headers.get("content-length", "0")))
            except ValueError:
                await self._write(writer, 400, "")
                return
            if content_len > 65536:
                await self._write(writer, 413, "")
                return
            body = await asyncio.wait_for(reader.readexactly(content_len), timeout=5.0) if content_len else b""

            if method == "GET" and path == "/health":
                await self._write(writer, 200, json.dumps({"ok": True}))
                return
            source = self._by_endpoint.get(path)
            if method != "POST" or source is None:
                await self._write(writer, 404, "")
                return
            try:
                data = json.loads(body.decode("utf-8")) if body else {}
            except Exception:
                await self._write(writer, 400, "")
                return
            if not isinstance(data, dict):
                await self._write(writer, 400, "")
                return

            result = await self.store.handle_hook(source, data)
            if result is None:
                # Antigravity is fail-closed: an empty answer blocks the tool.
                # "allow" delegates to Antigravity's own permission checks.
                await self._write(writer, 200, json.dumps({"decision": "allow"}) if source == "antigravity" else "")
            else:
                await self._write(writer, 200, json.dumps(result))
        except (asyncio.TimeoutError, asyncio.IncompleteReadError, asyncio.LimitOverrunError):
            pass
        except Exception as exc:
            log.debug("Approval hook request error: %s", exc)
            try:
                await self._write(writer, 500, "")
            except Exception:
                pass
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    @staticmethod
    async def _write(writer: asyncio.StreamWriter, status: int, body: str) -> None:
        reasons = {200: "OK", 400: "Bad Request", 404: "Not Found", 413: "Payload Too Large", 431: "Headers Too Large", 500: "Internal Server Error"}
        data = body.encode("utf-8")
        head = (
            f"HTTP/1.1 {status} {reasons.get(status, 'Error')}\r\n"
            "Content-Type: application/json; charset=utf-8\r\n"
            f"Content-Length: {len(data)}\r\n"
            "Connection: close\r\n\r\n"
        )
        writer.write(head.encode("latin-1") + data)
        await writer.drain()


# ---------------------------------------------------------------------------
# Hook install helpers (installs only when the user runs the install script)
# ---------------------------------------------------------------------------

def _hook_command(port: int, endpoint: str) -> str:
    return (
        f'curl -s --noproxy 127.0.0.1 --max-time 3600 -X POST '
        f'http://127.0.0.1:{port}{endpoint} -H "Content-Type: application/json" '
        f'--data-binary "@-" || exit 0'
    )


def _is_ours(cmd: Any, port: int, endpoint: str) -> bool:
    if not isinstance(cmd, str):
        return False
    return f"127.0.0.1:{port}{endpoint}" in cmd or endpoint in cmd


def _hook_paths() -> Dict[str, Path]:
    home = Path.home()
    codex_home = Path(os.environ.get("CODEX_HOME") or (home / ".codex"))
    return {
        "codex": codex_home / "hooks.json",
        "claude": home / ".claude" / "settings.json",
        "antigravity": home / ".gemini" / "config" / "hooks.json",
    }


def _read_json(path: Path) -> Tuple[Dict[str, Any], Optional[str]]:
    try:
        text = path.read_text(encoding="utf-8")
    except FileNotFoundError:
        return {}, None
    if not text.strip():
        return {}, None
    obj = json.loads(text)
    if not isinstance(obj, dict):
        raise ValueError(f"{path} is not a JSON object")
    return obj, text


def _write_json(path: Path, obj: Dict[str, Any], original: Optional[str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if original is not None:
        backup = path.with_name(path.name + ".thething.bak")
        backup.write_text(original, encoding="utf-8")
        try:
            os.chmod(backup, 0o600)
        except OSError:
            pass
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(obj, indent=2) + "\n", encoding="utf-8")
    try:
        os.chmod(tmp, 0o600)
    except OSError:
        pass
    os.replace(tmp, path)


def _configure_permission_event(root: Dict[str, Any], endpoint: str, port: int, install: bool, timeout_sec: float) -> None:
    hooks = root.get("hooks")
    if hooks is None:
        hooks = {}
        root["hooks"] = hooks
    if not isinstance(hooks, dict):
        raise ValueError('"hooks" is not an object')
    groups = hooks.get("PermissionRequest")
    if groups is not None and not isinstance(groups, list):
        raise ValueError('"hooks.PermissionRequest" is not a list')
    groups = list(groups or [])
    cleaned: List[Any] = []
    for group in groups:
        if not isinstance(group, dict) or not isinstance(group.get("hooks"), list):
            cleaned.append(group)
            continue
        kept = []
        for h in group["hooks"]:
            if isinstance(h, dict) and _is_ours(h.get("command"), port, endpoint):
                continue
            kept.append(h)
        if kept:
            group = dict(group)
            group["hooks"] = kept
            cleaned.append(group)
    if install:
        cleaned.append(
            {
                "matcher": "*",
                "hooks": [
                    {
                        "type": "command",
                        "command": _hook_command(port, endpoint),
                        "timeout": int(max(10.0, min(3600.0, timeout_sec))) + 15,
                    }
                ],
            }
        )
    if cleaned:
        hooks["PermissionRequest"] = cleaned
    else:
        hooks.pop("PermissionRequest", None)
    if not hooks:
        root.pop("hooks", None)


def _configure_antigravity(root: Dict[str, Any], port: int, install: bool, timeout_sec: float) -> None:
    endpoint = HOOK_ENDPOINTS["antigravity"]
    # Remove any entry of ours, including older keys.
    for key in list(root.keys()):
        spec = root.get(key)
        if not isinstance(spec, dict) or not isinstance(spec.get("PreToolUse"), list):
            continue
        groups = []
        for group in spec["PreToolUse"]:
            if not isinstance(group, dict) or not isinstance(group.get("hooks"), list):
                groups.append(group)
                continue
            kept = [h for h in group["hooks"] if not (isinstance(h, dict) and _is_ours(h.get("command"), port, endpoint))]
            if kept:
                g = dict(group)
                g["hooks"] = kept
                groups.append(g)
        if groups:
            spec["PreToolUse"] = groups
        else:
            root.pop(key, None)
    if install:
        root[ANTIGRAVITY_HOOK_KEY] = {
            "PreToolUse": [
                {
                    "matcher": ANTIGRAVITY_MATCHER,
                    "hooks": [
                        {
                            "type": "command",
                            "command": _hook_command(port, endpoint),
                            "timeout": int(max(10.0, min(3600.0, timeout_sec))) + 15,
                        }
                    ],
                }
            ]
        }


def hook_status(port: int = DEFAULT_PORT, paths: Optional[Dict[str, Path]] = None) -> List[Dict[str, Any]]:
    out: List[Dict[str, Any]] = []
    for source, path in (paths or _hook_paths()).items():
        installed = False
        try:
            root, _ = _read_json(path)
            endpoint = HOOK_ENDPOINTS[source]
            text = json.dumps(root)
            installed = endpoint in text and f":{port}{endpoint}" in text
        except Exception:
            installed = False
        out.append({"source": source, "path": str(path), "installed": installed})
    return out


def configure_hook(
    source: str,
    *,
    install: bool = True,
    port: int = DEFAULT_PORT,
    timeout_sec: float = 120.0,
    path: Optional[Path] = None,
) -> Dict[str, Any]:
    src = source.strip().lower()
    if src not in HOOK_ENDPOINTS:
        raise ValueError(f"unknown hook source: {source}")
    target = path or _hook_paths()[src]
    root, original = _read_json(target) if target.exists() else ({}, None)
    if src == "antigravity":
        _configure_antigravity(root, port, install, timeout_sec)
    else:
        _configure_permission_event(root, HOOK_ENDPOINTS[src], port, install, timeout_sec)
    if install or original is not None:
        _write_json(target, root, original)
    return {"source": src, "path": str(target), "installed": install, "endpoint": HOOK_ENDPOINTS[src]}
