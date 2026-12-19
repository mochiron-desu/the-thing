from __future__ import annotations

import asyncio
import logging
import os
import time
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

from daemon.events import CollectorHealth, EventBus, NormalizedEvent

log = logging.getLogger("the_thing.fs")

IGNORED_DIRS = {"node_modules", ".git", ".venv", "venv", "__pycache__", ".gradle", ".cache", "build", "target"}
TEMP_SUFFIXES = (".crdownload", ".part", ".tmp", ".download", ".swp", "~")
MUSIC_EXTS = {".mp3", ".flac", ".ogg", ".wav", ".m4a", ".opus"}
IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".webp", ".gif"}


class FilesystemWatcher:
    """
    Lightweight directory watcher with debouncing, noisy-dir exclusions,
    and download completion detection (tracks partial files until finalized).
    """

    def __init__(
        self,
        bus: EventBus,
        watch_dirs: Optional[List[Path]] = None,
        health: Optional[CollectorHealth] = None,
        poll_sec: float = 2.0,
    ) -> None:
        self.bus = bus
        self.watch_dirs = [p.expanduser() for p in (watch_dirs or [Path("~/Downloads").expanduser()])]
        self.health = health
        self.poll_sec = poll_sec

        self._task: Optional[asyncio.Task[None]] = None
        self._snapshots: Dict[Path, Dict[str, Tuple[int, float]]] = {}
        self._partial_files: Set[str] = set()

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._loop())

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass

    def _scan_dir(self, root: Path) -> Dict[str, Tuple[int, float]]:
        out: Dict[str, Tuple[int, float]] = {}
        if not root.is_dir():
            return out
        try:
            with os.scandir(root) as it:
                for entry in it:
                    name = entry.name
                    if name in IGNORED_DIRS or name.startswith("."):
                        continue
                    try:
                        st = entry.stat(follow_symlinks=False)
                        out[name] = (st.st_size, st.st_mtime)
                    except OSError:
                        continue
        except OSError:
            pass
        return out

    def partial_downloads(self) -> List[str]:
        """In-progress download files currently present in the watched dirs."""
        out: List[str] = []
        for snap in self._snapshots.values():
            out.extend(n for n in snap if n.endswith((".crdownload", ".part", ".download")))
        return out

    async def _loop(self) -> None:
        # Initial baseline without firing events
        for d in self.watch_dirs:
            self._snapshots[d] = self._scan_dir(d)

        while True:
            await asyncio.sleep(self.poll_sec)
            t0 = time.perf_counter()
            for d in self.watch_dirs:
                prev = self._snapshots.get(d, {})
                cur = self._scan_dir(d)
                self._snapshots[d] = cur

                # Track partial downloads
                for name in cur:
                    if name.endswith(TEMP_SUFFIXES):
                        self._partial_files.add(name)

                # Created files
                for name in cur.keys() - prev.keys():
                    if name.endswith(TEMP_SUFFIXES):
                        continue
                    ext = Path(name).suffix.lower()
                    is_download_dir = d.name.lower() == "downloads"
                    had_partial = any(p.startswith(name) for p in self._partial_files)
                    if is_download_dir or had_partial:
                        ev_type = "fs.download_complete"
                        self._partial_files = {p for p in self._partial_files if not p.startswith(name)}
                    elif ext in MUSIC_EXTS:
                        ev_type = "fs.new_music"
                    elif ext in IMAGE_EXTS:
                        ev_type = "fs.new_image"
                    else:
                        ev_type = "fs.file_created"

                    self.bus.emit(
                        NormalizedEvent(ev_type, "filesystem", {"dir": d.name, "name": name[:64]}, priority=56, ttl_sec=5.0),
                        dedup_window_sec=1.5,
                    )
                    if self.health:
                        self.health.event_count += 1

                # Deleted files (ignore temp cleanup)
                for name in prev.keys() - cur.keys():
                    if name.endswith(TEMP_SUFFIXES):
                        self._partial_files.discard(name)
                        continue
                    self.bus.emit(
                        NormalizedEvent("fs.file_deleted", "filesystem", {"dir": d.name, "name": name[:64]}, priority=42, ttl_sec=3.5),
                        dedup_window_sec=1.5,
                    )

            if self.health:
                self.health.record_ok((time.perf_counter() - t0) * 1000.0, f"dirs={len(self.watch_dirs)}")
