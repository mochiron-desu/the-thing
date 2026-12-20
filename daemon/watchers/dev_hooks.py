from __future__ import annotations

import asyncio
import datetime as dt
import json
import logging
import os
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot

log = logging.getLogger("the_thing.dev_hooks")

BUILD_TOOLS = {"gradle", "gradlew", "./gradlew", "mvn", "npm", "pnpm", "yarn", "vite", "cargo", "gcc", "g++", "clang", "make", "cmake"}
TEST_TOOLS = {"pytest", "jest", "vitest", "mocha", "ctest"}


def default_hook_socket_path() -> Path:
    runtime = os.environ.get("XDG_RUNTIME_DIR")
    if runtime:
        return Path(runtime) / "the-thing-hooks.sock"
    return Path(f"/tmp/the-thing-{os.getuid()}-hooks.sock")


class DevHooksWatcher:
    """
    Receives safe metadata events from Git hooks, Bash/Zsh shell hooks, and build/test wrappers
    over a restrictive (0600) local Unix domain socket, plus periodic Git branch/dirty reconciliation.
    """

    def __init__(
        self,
        bus: EventBus,
        health: Optional[CollectorHealth] = None,
        watched_repos: Optional[List[Path]] = None,
        git_reconcile_sec: float = 15.0,
        session_idle_reset_min: float = 2.0,
        activity_days: int = 35,
    ) -> None:
        self.bus = bus
        self.health = health
        self.watched_repos = watched_repos or []
        self.git_reconcile_sec = git_reconcile_sec
        self.session_idle_reset_sec = max(10.0, float(session_idle_reset_min) * 60.0)
        self.activity_days = max(1, int(activity_days))
        self.sock_path = default_hook_socket_path()

        self.git_repo: Optional[str] = None
        self.git_branch: Optional[str] = None
        self.git_dirty: bool = False
        self.git_modified: int = 0
        self.git_untracked: int = 0
        self.git_ahead: int = 0
        self.git_behind: int = 0
        self.git_conflict: bool = False

        self.build_status: str = "idle"
        self.build_tool: Optional[str] = None
        self.build_fail_streak: int = 0
        self.test_status: str = "idle"
        self.shell_running_cmd: Optional[str] = None
        self._active_cwd: Optional[Path] = None

        self._session_start_ts: Optional[float] = None
        self._last_activity_ts: Optional[float] = None
        self.commits_today: int = 0
        self.activity_35d: List[int] = [0] * self.activity_days
        self._last_activity_refresh_ts: float = 0.0

        self._server: Optional[asyncio.AbstractServer] = None
        self._git_task: Optional[asyncio.Task[None]] = None

    def start(self) -> None:
        if self._server is None:
            asyncio.create_task(self._start_socket())
        if self._git_task is None:
            self._git_task = asyncio.create_task(self._git_reconcile_loop())

    async def stop(self) -> None:
        if self._git_task:
            self._git_task.cancel()
            try:
                await self._git_task
            except asyncio.CancelledError:
                pass
        if self._server:
            self._server.close()
            await self._server.wait_closed()
        try:
            if self.sock_path.exists():
                self.sock_path.unlink()
        except OSError:
            pass

    def note_activity(self, active: bool, now: Optional[float] = None) -> None:
        """Track continuous session duration, resetting after an idle gap >= session_idle_reset_sec."""
        ts = time.time() if now is None else now
        if not active:
            if self._last_activity_ts is not None and (ts - self._last_activity_ts) >= self.session_idle_reset_sec:
                self._session_start_ts = None
                self._last_activity_ts = None
            return
        if self._last_activity_ts is None or (ts - self._last_activity_ts) >= self.session_idle_reset_sec:
            self._session_start_ts = ts
        self._last_activity_ts = ts

    def session_minutes_at(self, now: Optional[float] = None) -> float:
        if self._session_start_ts is None or self._last_activity_ts is None:
            return 0.0
        ts = time.time() if now is None else now
        if (ts - self._last_activity_ts) >= self.session_idle_reset_sec:
            return 0.0
        return max(0.0, (ts - self._session_start_ts) / 60.0)

    def apply_to(self, snap: TelemetrySnapshot, now: Optional[float] = None) -> None:
        snap.git_repo = self.git_repo
        snap.git_branch = self.git_branch
        snap.git_dirty = self.git_dirty
        snap.git_modified = self.git_modified
        snap.git_untracked = self.git_untracked
        snap.git_ahead = self.git_ahead
        snap.git_behind = self.git_behind
        snap.git_conflict = self.git_conflict
        snap.build_status = self.build_status
        snap.build_tool = self.build_tool
        snap.build_fail_streak = self.build_fail_streak
        snap.test_status = self.test_status
        snap.shell_running_cmd = self.shell_running_cmd
        snap.session_minutes = round(self.session_minutes_at(now), 2)
        snap.commits_today = self.commits_today
        snap.activity_35d = list(self.activity_35d)

    async def _start_socket(self) -> None:
        try:
            if self.sock_path.exists():
                self.sock_path.unlink()
            self._server = await asyncio.start_unix_server(self._handle_conn, path=str(self.sock_path))
            os.chmod(self.sock_path, 0o600)
            if self.health:
                self.health.record_ok(0.1, f"sock={self.sock_path.name}")
        except Exception as exc:
            if self.health:
                self.health.record_error(str(exc))

    async def _handle_conn(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            raw = await asyncio.wait_for(reader.read(4096), timeout=2.0)
            if raw:
                for line in raw.decode("utf-8", errors="replace").splitlines():
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        msg = json.loads(line)
                        if isinstance(msg, dict):
                            self._process_hook_msg(msg)
                    except Exception:
                        continue
        except Exception:
            pass
        finally:
            writer.close()

    def _process_hook_msg(self, msg: Dict[str, Any]) -> None:
        ev_type = str(msg.get("type", ""))[:64]
        source = str(msg.get("source", "hook"))[:32]
        data = msg.get("data") if isinstance(msg.get("data"), dict) else {}

        if "cwd" in data and isinstance(data["cwd"], str):
            p = Path(data["cwd"])
            if p.is_dir():
                self._active_cwd = p

        # Shell command lifecycle (safe metadata only: command basename, no args)
        if ev_type == "shell.started":
            cmd = str(data.get("cmd", ""))[:40]
            self.shell_running_cmd = cmd or None
            if cmd == "ssh":
                self.bus.emit(NormalizedEvent("net.ssh_started", "shell", {"cmd": "ssh"}, priority=58, ttl_sec=5.0))
            elif cmd in BUILD_TOOLS:
                self.build_status = "running"
                self.build_tool = cmd
                self.bus.emit(NormalizedEvent("build.started", "shell", {"tool": cmd}, priority=62, ttl_sec=4.0))
            elif cmd in TEST_TOOLS:
                self.test_status = "running"
                self.bus.emit(NormalizedEvent("test.started", "shell", {"tool": cmd}, priority=62, ttl_sec=4.0))

        elif ev_type == "shell.completed":
            cmd = str(data.get("cmd", ""))[:40]
            exit_code = int(data.get("exit_code", 0))
            duration = float(data.get("duration_sec", 0.0))
            self.shell_running_cmd = None
            if cmd in BUILD_TOOLS:
                self.build_status = "passed" if exit_code == 0 else "failed"
                self.build_tool = cmd
                self.build_fail_streak = 0 if exit_code == 0 else self.build_fail_streak + 1
                self.bus.emit(
                    NormalizedEvent(
                        "build.succeeded" if exit_code == 0 else "build.failed",
                        "build",
                        {"tool": cmd, "exit_code": exit_code, "duration_sec": round(duration, 1)},
                        priority=72 if exit_code != 0 else 68,
                        ttl_sec=6.0,
                    )
                )
            elif cmd in TEST_TOOLS:
                self.test_status = "passed" if exit_code == 0 else "failed"
                self.bus.emit(
                    NormalizedEvent(
                        "test.passed" if exit_code == 0 else "test.failed",
                        "test",
                        {"tool": cmd, "exit_code": exit_code, "duration_sec": round(duration, 1)},
                        priority=72 if exit_code != 0 else 68,
                        ttl_sec=6.0,
                    )
                )
            elif duration >= 10.0:
                self.bus.emit(
                    NormalizedEvent(
                        "shell.long_completed",
                        "shell",
                        {"cmd": cmd, "exit_code": exit_code, "duration_sec": round(duration, 1)},
                        priority=60,
                        ttl_sec=5.0,
                    )
                )

        elif ev_type in ("build.started", "build.succeeded", "build.failed"):
            self.build_tool = str(data.get("tool", self.build_tool or "build"))[:32]
            if ev_type == "build.started":
                self.build_status = "running"
            elif ev_type == "build.succeeded":
                self.build_status = "passed"
                self.build_fail_streak = 0
            else:
                self.build_status = "failed"
                self.build_fail_streak += 1
            self.bus.emit(NormalizedEvent(ev_type, source, data, priority=70, ttl_sec=6.0))

        elif ev_type in ("test.started", "test.passed", "test.failed"):
            self.test_status = "running" if ev_type == "test.started" else ("passed" if ev_type == "test.passed" else "failed")
            self.bus.emit(NormalizedEvent(ev_type, source, data, priority=70, ttl_sec=6.0))

        elif ev_type.startswith("git."):
            if "branch" in data:
                self.git_branch = str(data["branch"])[:64]
            self.bus.emit(NormalizedEvent(ev_type, "git", data, priority=65, ttl_sec=5.5))

        if self.health:
            self.health.event_count += 1
            self.health.record_ok(0.1, f"repo={self.git_repo} branch={self.git_branch} build={self.build_status}")

    async def _reconcile_git_once(self, repo: Path) -> None:
        if not (repo / ".git").exists():
            return
        try:
            proc = await asyncio.create_subprocess_exec(
                "git",
                "-C",
                str(repo),
                "status",
                "--porcelain=v2",
                "--branch",
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.DEVNULL,
            )
            out, _ = await asyncio.wait_for(proc.communicate(), timeout=2.0)
            if proc.returncode != 0:
                return
            branch = None
            ahead = 0
            behind = 0
            modified = 0
            untracked = 0
            conflict = False
            for line in out.decode("utf-8", errors="replace").splitlines():
                if line.startswith("# branch.head "):
                    branch = line.split(" ", 2)[2].strip()
                elif line.startswith("# branch.ab "):
                    parts = line.split()
                    for p in parts[2:]:
                        if p.startswith("+"):
                            ahead = int(p[1:])
                        elif p.startswith("-"):
                            behind = abs(int(p[1:]))
                elif line.startswith("u "):
                    conflict = True
                    modified += 1
                elif line.startswith(("1 ", "2 ")):
                    modified += 1
                elif line.startswith("? "):
                    untracked += 1

            self.git_repo = repo.name
            self.git_branch = branch
            self.git_ahead = ahead
            self.git_behind = behind
            self.git_modified = modified
            self.git_untracked = untracked
            self.git_conflict = conflict
            self.git_dirty = (modified + untracked) > 0
        except Exception:
            pass

    async def _refresh_activity_once(self) -> None:
        days = self.activity_days
        today = dt.date.today()
        start_day = today - dt.timedelta(days=days - 1)
        counts: Dict[str, int] = {}
        seen_repos = set()
        repos = list(self.watched_repos)
        if self._active_cwd is not None:
            repos.append(self._active_cwd)
        since_arg = f"{start_day.isoformat()} 00:00:00"
        for repo in repos:
            key = str(repo.resolve()) if repo.exists() else str(repo)
            if key in seen_repos or not (repo / ".git").exists():
                continue
            seen_repos.add(key)
            try:
                proc = await asyncio.create_subprocess_exec(
                    "git",
                    "-C",
                    str(repo),
                    "log",
                    f"--since={since_arg}",
                    "--format=%ad",
                    "--date=short",
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                out, _ = await asyncio.wait_for(proc.communicate(), timeout=5.0)
                if proc.returncode != 0:
                    continue
                for line in out.decode("utf-8", errors="replace").splitlines():
                    d = line.strip()
                    if len(d) == 10:
                        counts[d] = counts.get(d, 0) + 1
            except Exception:
                continue
        buckets = [
            counts.get((start_day + dt.timedelta(days=i)).isoformat(), 0)
            for i in range(days)
        ]
        self.activity_35d = buckets
        self.commits_today = buckets[-1] if buckets else 0
        self._last_activity_refresh_ts = time.monotonic()

    async def _git_reconcile_loop(self) -> None:
        while True:
            repo = self._active_cwd or (self.watched_repos[0] if self.watched_repos else None)
            if repo:
                await self._reconcile_git_once(repo)
            if self._last_activity_refresh_ts == 0.0 or (time.monotonic() - self._last_activity_refresh_ts) >= 900.0:
                await self._refresh_activity_once()
            await asyncio.sleep(self.git_reconcile_sec)
