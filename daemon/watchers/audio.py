from __future__ import annotations

import asyncio
import logging
import re
import time
from typing import Optional

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot

log = logging.getLogger("the_thing.audio")

_VOL_RE = re.compile(r"(\d+)%")


class AudioWatcher:
    """Event-driven PipeWire/PulseAudio watcher using `pactl subscribe` (no per-second polling)."""

    def __init__(self, bus: EventBus, health: Optional[CollectorHealth] = None) -> None:
        self.bus = bus
        self.health = health

        self.has_raw_playback = False
        self.active_audio_streams = 0
        self.mic_active = False
        self.mic_muted = False
        self.camera_active = False
        self.output_device_type = "speaker"  # speaker | headphones | bluetooth | unknown
        self.volume_percent: Optional[int] = None

        self._task: Optional[asyncio.Task[None]] = None
        self._proc: Optional[asyncio.subprocess.Process] = None
        self._refresh_pending = False

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._subscribe_loop())

    async def stop(self) -> None:
        if self._proc and self._proc.returncode is None:
            self._proc.terminate()
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass

    def apply_to(self, snap: TelemetrySnapshot) -> None:
        snap.mic_active = self.mic_active
        snap.mic_muted = self.mic_muted
        snap.camera_active = self.camera_active
        snap.active_audio_streams = self.active_audio_streams
        snap.output_device_type = self.output_device_type
        snap.volume_percent = self.volume_percent

    async def _run_pactl(self, *args: str) -> str:
        proc = await asyncio.create_subprocess_exec(
            "pactl",
            *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
        )
        out, _ = await asyncio.wait_for(proc.communicate(), timeout=2.0)
        return out.decode("utf-8", errors="replace")

    async def refresh(self) -> None:
        t0 = time.perf_counter()
        try:
            sink_inputs, source_outputs, default_sink, src_mute, sink_vol = await asyncio.gather(
                self._run_pactl("list", "sink-inputs"),
                self._run_pactl("list", "source-outputs"),
                self._run_pactl("get-default-sink"),
                self._run_pactl("get-source-mute", "@DEFAULT_SOURCE@"),
                self._run_pactl("get-sink-volume", "@DEFAULT_SINK@"),
            )

            # Active playback streams
            streams = 0
            for block in sink_inputs.split("Sink Input #")[1:]:
                if "Corked: no" in block:
                    streams += 1
            self.active_audio_streams = streams
            self.has_raw_playback = streams > 0

            # Active mic capture (ignore pavucontrol peak meters)
            mic = False
            for block in source_outputs.split("Source Output #")[1:]:
                if "Corked: no" in block and "pavucontrol" not in block.lower():
                    mic = True
                    break
            prev_mic = self.mic_active
            self.mic_active = mic
            if mic != prev_mic:
                self.bus.emit(
                    NormalizedEvent("audio.mic_active" if mic else "audio.mic_idle", "pipewire", {"active": mic}, priority=70, ttl_sec=4.0)
                )

            # Mic mute
            muted = "yes" in src_mute.lower()
            if muted != self.mic_muted:
                self.bus.emit(NormalizedEvent("audio.mic_muted" if muted else "audio.mic_unmuted", "pipewire", {"muted": muted}, priority=55, ttl_sec=3.5))
            self.mic_muted = muted

            # Default output device heuristic
            sink_name = default_sink.strip().lower()
            if "bluez" in sink_name:
                self.output_device_type = "bluetooth"
            elif "headphone" in sink_name or "headset" in sink_name or "usb" in sink_name:
                self.output_device_type = "headphones"
            elif sink_name:
                self.output_device_type = "speaker"

            # Volume %
            m = _VOL_RE.search(sink_vol)
            if m:
                vol = int(m.group(1))
                if self.volume_percent is not None and abs(vol - self.volume_percent) >= 3:
                    self.bus.emit(
                        NormalizedEvent("audio.volume_changed", "pipewire", {"volume": vol}, priority=40, ttl_sec=2.5),
                        dedup_window_sec=0.8,
                    )
                self.volume_percent = vol

            # Lightweight camera check via /sys/class/video4linux or open fd? Skip heavy lsof; check pipewire camera nodes only if needed
            if self.health:
                self.health.record_ok(
                    (time.perf_counter() - t0) * 1000.0,
                    f"streams={streams} mic={mic} out={self.output_device_type} vol={self.volume_percent}%",
                )
        except Exception as exc:
            if self.health:
                self.health.record_error(str(exc))

    def _schedule_refresh(self) -> None:
        if self._refresh_pending:
            return
        self._refresh_pending = True

        async def _debounced() -> None:
            try:
                await asyncio.sleep(0.15)
                await self.refresh()
            finally:
                self._refresh_pending = False

        asyncio.create_task(_debounced())

    async def _subscribe_loop(self) -> None:
        backoff = 2.0
        while True:
            try:
                await self.refresh()
                self._proc = await asyncio.create_subprocess_exec(
                    "pactl",
                    "subscribe",
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                assert self._proc.stdout is not None
                backoff = 2.0
                while True:
                    raw = await self._proc.stdout.readline()
                    if not raw:
                        break
                    line = raw.decode("utf-8", errors="replace")
                    if any(k in line for k in ("sink-input", "source-output", "sink ", "source ")):
                        self._schedule_refresh()
                await self._proc.wait()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if self.health:
                    self.health.record_error(str(exc))
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2.0)
