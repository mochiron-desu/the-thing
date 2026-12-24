from __future__ import annotations

import time
from dataclasses import dataclass
from typing import Dict, Optional, Tuple

from dbus_next.aio import MessageBus
from dbus_next.constants import BusType, MessageType
from dbus_next.message import Message

from daemon.events import CollectorHealth

DBUS_NAME = "org.freedesktop.DBus"
DBUS_PATH = "/org/freedesktop/DBus"
MPRIS_PATH = "/org/mpris/MediaPlayer2"
PLAYER_IFACE = "org.mpris.MediaPlayer2.Player"
PROPS_IFACE = "org.freedesktop.DBus.Properties"


@dataclass
class MediaStatus:
    playing: bool = False
    player: Optional[str] = None
    title: Optional[str] = None
    artist: Optional[str] = None
    album: Optional[str] = None
    artwork_uri: Optional[str] = None
    shuffle: Optional[bool] = None
    loop_status: Optional[str] = None


class MediaWatcher:
    """Queries MPRIS players over D-Bus with raw property calls and falls back to raw audio."""

    def __init__(self, health: Optional[CollectorHealth] = None) -> None:
        self.health = health
        self._bus: Optional[MessageBus] = None
        self._active_bus_name: Optional[str] = None

    def _record(self, note: str, t0: float) -> None:
        if self.health:
            self.health.record_ok((time.perf_counter() - t0) * 1000.0, note)

    async def _ensure_bus(self) -> Optional[MessageBus]:
        if self._bus is None or not self._bus.connected:
            try:
                self._bus = await MessageBus(bus_type=BusType.SESSION).connect()
            except Exception:
                self._bus = None
        return self._bus

    async def _call(self, bus: MessageBus, **kwargs) -> Optional[object]:
        """Send one D-Bus method call and return body[0], or None on any failure."""
        reply = await bus.call(Message(**kwargs))
        if reply.message_type == MessageType.ERROR or not reply.body:
            return None
        return reply.body[0]

    async def _mpris_names(self, bus: MessageBus) -> list:
        names = await self._call(
            bus, destination=DBUS_NAME, path=DBUS_PATH, interface=DBUS_NAME, member="ListNames"
        )
        return [n for n in (names or []) if n.startswith("org.mpris.MediaPlayer2.")]

    async def _read_player_props(self, bus: MessageBus, name: str) -> Dict[str, object]:
        """Read Player properties with a raw GetAll call.

        Introspection is not used: some players (Chromium) answer Introspect with an
        empty <node />, so proxy-based property access fails there.
        """
        props = await self._call(
            bus,
            destination=name,
            path=MPRIS_PATH,
            interface=PROPS_IFACE,
            member="GetAll",
            signature="s",
            body=[PLAYER_IFACE],
        )
        return props or {}

    @staticmethod
    def _val(props: Dict[str, object], key: str):
        item = props.get(key)
        return getattr(item, "value", item)

    def _status_from(self, bus_name: str, props: Dict[str, object], playing: bool) -> MediaStatus:
        meta = self._val(props, "Metadata") or {}
        artists = self._val(meta, "xesam:artist")
        artist = ", ".join(artists) if isinstance(artists, list) and artists else None
        return MediaStatus(
            playing=playing,
            player=bus_name.replace("org.mpris.MediaPlayer2.", "").split(".")[0],
            title=self._as_str(self._val(meta, "xesam:title")),
            artist=artist,
            album=self._as_str(self._val(meta, "xesam:album")),
            artwork_uri=self._as_str(self._val(meta, "mpris:artUrl")),
        )

    @staticmethod
    def _as_str(value) -> Optional[str]:
        return str(value) if value else None

    async def _scan_players(self) -> Tuple[Optional[MediaStatus], Optional[MediaStatus]]:
        """Return (playing, paused) across all MPRIS players."""
        bus = await self._ensure_bus()
        if bus is None:
            return None, None
        try:
            paused: Optional[MediaStatus] = None
            for name in await self._mpris_names(bus):
                try:
                    props = await self._read_player_props(bus, name)
                except Exception:
                    continue
                playing = str(self._val(props, "PlaybackStatus") or "") == "Playing"
                status = self._status_from(name, props, playing)
                if playing:
                    self._active_bus_name = name
                    return status, paused
                if paused is None and status.title:
                    self._active_bus_name = name
                    paused = status
            return None, paused
        except Exception as exc:
            self._bus = None
            if self.health:
                self.health.record_error(str(exc))
            return None, None

    async def poll(self, detect_raw_audio: bool = True, raw_audio_active: bool = False) -> MediaStatus:
        t0 = time.perf_counter()
        playing, paused = await self._scan_players()
        if playing is not None:
            self._record(f"playing={playing.player}", t0)
            return playing
        if detect_raw_audio and raw_audio_active:
            return MediaStatus(playing=True, player="audio", title="Audio Playing")
        if paused is not None:
            self._record(f"paused={paused.player}", t0)
            return paused
        self._record("idle", t0)
        return MediaStatus()

    async def control(self, action: str) -> bool:
        """Send PlayPause, Next, or Previous to the active MPRIS player."""
        members = {"play_pause": "PlayPause", "next": "Next", "previous": "Previous"}
        member = members.get(action)
        bus = await self._ensure_bus() if member and self._active_bus_name else None
        if bus is None:
            return False
        try:
            reply = await bus.call(
                Message(
                    destination=self._active_bus_name,
                    path=MPRIS_PATH,
                    interface=PLAYER_IFACE,
                    member=member,
                    signature="",
                )
            )
            return reply.message_type != MessageType.ERROR
        except Exception:
            return False
