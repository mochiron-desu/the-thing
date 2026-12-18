from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Optional

from dbus_next.aio import MessageBus
from dbus_next.constants import BusType


@dataclass
class MediaStatus:
    playing: bool = False
    player: Optional[str] = None
    title: Optional[str] = None
    artist: Optional[str] = None


class MediaWatcher:
    """Queries MPRIS players over D-Bus and falls back to pactl audio streams."""

    def __init__(self) -> None:
        self._bus: Optional[MessageBus] = None
        self._active_bus_name: Optional[str] = None

    async def _ensure_bus(self) -> Optional[MessageBus]:
        if self._bus is None or not self._bus.connected:
            try:
                self._bus = await MessageBus(bus_type=BusType.SESSION).connect()
            except Exception:
                self._bus = None
        return self._bus

    async def _has_raw_audio_stream(self) -> bool:
        try:
            proc = await asyncio.create_subprocess_exec(
                "pactl",
                "list",
                "sink-inputs",
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.DEVNULL,
            )
            out, _ = await asyncio.wait_for(proc.communicate(), timeout=2.0)
            text = out.decode("utf-8", errors="replace")
            return "Corked: no" in text
        except Exception:
            return False

    async def poll(self, detect_raw_audio: bool = True) -> MediaStatus:
        bus = await self._ensure_bus()
        if bus is not None:
            try:
                introspection = await bus.introspect("org.freedesktop.DBus", "/org/freedesktop/DBus")
                dbus_obj = bus.get_proxy_object("org.freedesktop.DBus", "/org/freedesktop/DBus", introspection)
                dbus_iface = dbus_obj.get_interface("org.freedesktop.DBus")
                names = await dbus_iface.call_list_names()
                mpris_names = [n for n in names if n.startswith("org.mpris.MediaPlayer2.")]

                fallback_paused: Optional[MediaStatus] = None
                for name in mpris_names:
                    try:
                        intr = await bus.introspect(name, "/org/mpris/MediaPlayer2")
                        obj = bus.get_proxy_object(name, "/org/mpris/MediaPlayer2", intr)
                        props = obj.get_interface("org.freedesktop.DBus.Properties")
                        status_var = await props.call_get("org.mpris.MediaPlayer2.Player", "PlaybackStatus")
                        status = str(status_var.value)

                        meta_var = await props.call_get("org.mpris.MediaPlayer2.Player", "Metadata")
                        meta = meta_var.value or {}
                        title = meta.get("xesam:title").value if "xesam:title" in meta else None
                        artists_val = meta.get("xesam:artist").value if "xesam:artist" in meta else None
                        artist = ", ".join(artists_val) if isinstance(artists_val, list) and artists_val else None
                        player_short = name.replace("org.mpris.MediaPlayer2.", "").split(".")[0]

                        if status == "Playing":
                            self._active_bus_name = name
                            return MediaStatus(
                                playing=True,
                                player=player_short,
                                title=str(title) if title else None,
                                artist=str(artist) if artist else None,
                            )
                        elif fallback_paused is None and title:
                            self._active_bus_name = name
                            fallback_paused = MediaStatus(
                                playing=False,
                                player=player_short,
                                title=str(title),
                                artist=str(artist) if artist else None,
                            )
                    except Exception:
                        continue

                if fallback_paused is not None:
                    if detect_raw_audio and await self._has_raw_audio_stream():
                        return MediaStatus(playing=True, player="audio", title="Audio Playing")
                    return fallback_paused
            except Exception:
                pass

        if detect_raw_audio and await self._has_raw_audio_stream():
            return MediaStatus(playing=True, player="audio", title="Audio Playing")

        return MediaStatus(playing=False)

    async def control(self, action: str) -> bool:
        """Send PlayPause, Next, or Previous to the active MPRIS player."""
        method_map = {
            "play_pause": "PlayPause",
            "next": "Next",
            "previous": "Previous",
        }
        method = method_map.get(action)
        if not method or not self._active_bus_name:
            return False
        bus = await self._ensure_bus()
        if not bus:
            return False
        try:
            intr = await bus.introspect(self._active_bus_name, "/org/mpris/MediaPlayer2")
            obj = bus.get_proxy_object(self._active_bus_name, "/org/mpris/MediaPlayer2", intr)
            player = obj.get_interface("org.mpris.MediaPlayer2.Player")
            await getattr(player, f"call_{action}")()
            return True
        except Exception:
            return False
