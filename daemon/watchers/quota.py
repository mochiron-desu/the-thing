from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

log = logging.getLogger("the_thing.quota")

DEFAULT_HISTORY_PATH = "~/.local/state/the-thing/quota-history.json"
MAX_HISTORY_POINTS = 240


def _group_label(raw: str) -> str:
    name = raw.replace(" models", "").replace(" Models", "").strip()
    if not name:
        return "Antigravity"
    return name


def parse_usage_json(raw: str) -> Optional[Dict[str, Any]]:
    """Parse `agy usage --json` output into the phone dashboard quota block."""
    try:
        data = json.loads(raw)
    except Exception:
        return None
    if not isinstance(data, dict) or data.get("status") != "SUCCESS":
        return None
    command = data.get("command")
    if not isinstance(command, dict) or command.get("name") != "usage":
        return None
    body = command.get("data")
    if not isinstance(body, dict):
        return None
    groups_raw = body.get("groups")
    if not isinstance(groups_raw, list):
        return None

    groups: List[Dict[str, Any]] = []
    lowest: Optional[Dict[str, Any]] = None
    for group in groups_raw:
        if not isinstance(group, dict):
            continue
        group_name = _group_label(str(group.get("name") or ""))
        limits: List[Dict[str, Any]] = []
        buckets = group.get("buckets")
        if not isinstance(buckets, list):
            continue
        for bucket in buckets:
            if not isinstance(bucket, dict) or bucket.get("disabled") is True:
                continue
            fraction = bucket.get("remaining_fraction")
            if fraction is None:
                fraction = bucket.get("remainingFraction")
            if not isinstance(fraction, (int, float)) or fraction < 0 or fraction > 1:
                continue
            window = str(bucket.get("window") or "")
            bucket_id = str(bucket.get("id") or "").lower()
            if window == "5h" or "5h" in bucket_id:
                label = "5-hour"
            elif window == "weekly" or "weekly" in bucket_id:
                label = "Weekly"
            else:
                label = str(bucket.get("name") or bucket_id or "Limit").replace(" Limit Remaining", "")
            percent_left = round(float(fraction) * 100.0)
            limit = {
                "label": label,
                "percent_left": percent_left,
                "resets_at": bucket.get("reset_time") or bucket.get("resetTime"),
                "window": window,
            }
            limits.append(limit)
            if lowest is None or percent_left < lowest["percent_left"]:
                lowest = {
                    "percent_left": percent_left,
                    "group": group_name,
                    "label": label,
                }
        if limits:
            groups.append({"name": group_name, "limits": limits})

    if not groups:
        return None
    return {
        "available": True,
        "source": "antigravity",
        "groups": groups,
        "lowest": lowest,
        "updated_at": round(time.time(), 3),
    }


def weekly_series(parsed: Dict[str, Any]) -> Dict[str, float]:
    """Weekly remaining percents keyed as '<group>/Weekly'."""
    out: Dict[str, float] = {}
    for group in parsed.get("groups", []) or []:
        if not isinstance(group, dict):
            continue
        name = str(group.get("name") or "")
        for limit in group.get("limits", []) or []:
            if isinstance(limit, dict) and limit.get("label") == "Weekly":
                out[f"{name}/Weekly"] = float(limit.get("percent_left", 0))
                break
    return out


def _downsample(history: List[Dict[str, Any]], max_points: int = MAX_HISTORY_POINTS) -> List[Dict[str, Any]]:
    if len(history) <= max_points:
        return [{"ts": h.get("ts"), "values": dict(h.get("values", {}))} for h in history]
    last_index = len(history) - 1
    picked: List[Dict[str, Any]] = []
    seen = set()
    for i in range(max_points):
        idx = round(i * last_index / (max_points - 1))
        if idx in seen:
            continue
        seen.add(idx)
        h = history[idx]
        picked.append({"ts": h.get("ts"), "values": dict(h.get("values", {}))})
    return picked


def _unavailable() -> Dict[str, Any]:
    return {
        "available": False,
        "source": "antigravity",
        "groups": [],
        "lowest": None,
        "updated_at": None,
    }


class QuotaWatcher:
    """Polls `agy usage --json` and saves weekly quota snapshots every few minutes."""

    def __init__(
        self,
        binary: str = "",
        interval_sec: float = 120.0,
        snapshot_interval_sec: float = 300.0,
        history_path: str = DEFAULT_HISTORY_PATH,
        history_days: float = 8.0,
    ) -> None:
        self.binary = binary
        self.interval_sec = max(30.0, interval_sec)
        self.snapshot_interval_sec = max(60.0, snapshot_interval_sec)
        self.history_path = Path(history_path).expanduser()
        self.history_days = max(1.0, history_days)
        self._data: Dict[str, Any] = _unavailable()
        self._next_at = 0.0
        self._task: Optional[asyncio.Task] = None
        self._history: List[Dict[str, Any]] = self._load_history()
        self._last_snapshot_ts: float = self._history[-1]["ts"] if self._history else 0.0

    def _load_history(self) -> List[Dict[str, Any]]:
        try:
            raw = json.loads(self.history_path.read_text(encoding="utf-8"))
        except Exception:
            return []
        entries = raw.get("entries") if isinstance(raw, dict) else raw
        if not isinstance(entries, list):
            return []
        out: List[Dict[str, Any]] = []
        for entry in entries:
            if not isinstance(entry, dict):
                continue
            ts = entry.get("ts")
            values = entry.get("values")
            if not isinstance(ts, (int, float)) or not isinstance(values, dict):
                continue
            clean_vals = {
                str(k): float(v)
                for k, v in values.items()
                if isinstance(v, (int, float))
            }
            if clean_vals:
                out.append({"ts": float(ts), "values": clean_vals})
        out.sort(key=lambda e: e["ts"])
        return out

    def _save_history(self) -> None:
        try:
            self.history_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.history_path.with_suffix(self.history_path.suffix + ".tmp")
            tmp.write_text(json.dumps({"entries": self._history}), encoding="utf-8")
            os.replace(tmp, self.history_path)
        except Exception as exc:
            log.debug("Quota history save failed: %s", exc)

    def _record_snapshot(self, now: float) -> None:
        if now - self._last_snapshot_ts < self.snapshot_interval_sec:
            return
        values = weekly_series(self._data)
        if not values:
            return
        cutoff = now - self.history_days * 86400.0
        self._history = [h for h in self._history if h["ts"] >= cutoff]
        self._history.append({"ts": round(now, 1), "values": values})
        self._last_snapshot_ts = now
        self._save_history()

    def _find_binary(self) -> Optional[str]:
        if self.binary:
            path = Path(self.binary).expanduser()
            return str(path) if path.is_file() else (shutil.which(self.binary) or None)
        local = Path.home() / ".gemini" / "bin" / "agy"
        if local.is_file():
            return str(local)
        return shutil.which("agy")

    async def _refresh(self) -> None:
        binary = self._find_binary()
        if not binary:
            self._data = _unavailable()
            return
        env = dict(os.environ)
        env["AGY_CLI_DISABLE_AUTO_UPDATE"] = "true"
        env["BROWSER"] = "false"
        try:
            proc = await asyncio.create_subprocess_exec(
                binary,
                "usage",
                "--json",
                stdin=asyncio.subprocess.DEVNULL,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                env=env,
            )
            try:
                stdout, _ = await asyncio.wait_for(proc.communicate(), timeout=20.0)
            except asyncio.TimeoutError:
                proc.kill()
                await proc.wait()
                return
        except Exception as exc:
            log.debug("Quota refresh failed: %s", exc)
            return
        if proc.returncode != 0:
            return
        parsed = parse_usage_json(stdout.decode("utf-8", errors="ignore"))
        if parsed is not None:
            self._data = parsed
            self._record_snapshot(time.time())

    def snapshot(self) -> Dict[str, Any]:
        data = dict(self._data)
        if isinstance(data.get("groups"), list):
            data["groups"] = [
                {**g, "limits": [dict(lim) for lim in g.get("limits", [])]}
                for g in data["groups"]
            ]
        if isinstance(data.get("lowest"), dict):
            data["lowest"] = dict(data["lowest"])
        now = time.time()
        cutoff = now - self.history_days * 86400.0
        recent = [h for h in self._history if h["ts"] >= cutoff]
        data["history"] = _downsample(recent)
        return data

    def observe(self, enabled: bool = True, now: Optional[float] = None) -> Dict[str, Any]:
        current = time.time() if now is None else now
        if not enabled:
            self._data = _unavailable()
            return self.snapshot()
        if current >= self._next_at and (self._task is None or self._task.done()):
            self._next_at = current + self.interval_sec
            self._task = asyncio.create_task(self._refresh())
        return self.snapshot()
