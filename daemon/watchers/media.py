from __future__ import annotations

import time
from dataclasses import dataclass
from typing import Dict, Optional, Tuple

from dbus_next.aio import MessageBus
from dbus_next.constants import BusType

from daemon.events import CollectorHealth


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
    """Queries MPRIS players over D-Bus with cached introspection proxies and falls back to AudioWatcher."""

    def __init__(self, health: Optional[CollectorHealth] = None) -> None:
        self.health = health
        self._bus: Optional[MessageBus] = None
        self._active_bus_name: Optional[str] = None
        self._dbus_iface = None
        self._player_cache: Dict[str, Tuple[object, object]] = {}  # bus_name -> (props_iface, player_iface)

    async def _ensure_bus(self) -> Optional[MessageBus]:
        if self._bus is None or not self._bus.connected:
            try:
                self._bus = await MessageBus(bus_type=BusType.SESSION).connect()
                intro = await self._bus.introspect("org.freedesktop.DBus", "/org/freedesktop/DBus")
                dbus_obj = self._bus.get_proxy_object("org.freedesktop.DBus", "/org/freedesktop/DBus", intro)
                self._dbus_iface = dbus_obj.get_interface("org.freedesktop.DBus")
                self._player_cache.clear()
            except Exception:
                self._bus = None
                self._dbus_iface = None
        return self._bus

    async def _get_player_ifaces(self, bus: MessageBus, name: str):
        cached = self._player_cache.get(name)
        if cached is not None:
            return cached
        intr = await bus.introspect(name, "/org/mpris/MediaPlayer2")
        obj = bus.get_proxy_object(name, "/org/mpris/MediaPlayer2", intr)
        props = obj.get_interface("org.freedesktop.DBus.Properties")
        player = obj.get_interface("org.mpris.MediaPlayer2.Player")
        self._player_cache[name] = (props, player)
        return props, player

    async def poll(self, detect_raw_audio: bool = True, raw_audio_active: bool = False) -> MediaStatus:
        t0 = time.perf_counter()
        bus = await self._ensure_bus()
        if bus is not None and self._dbus_iface is not None:
            try:
                names = await self._dbus_iface.call_list_names()
                mpris_names = [n for n in names if n.startswith("org.mpris.MediaPlayer2.")]

                # Evict vanished players from cache
                active_set = set(mpris_names)
                for stale in [k for k in self._player_cache if k not in active_set]:
                    self._player_cache.pop(stale, None)

                fallback_paused: Optional[MediaStatus] = None
                for name in mpris_names:
                    try:
                        props, _ = await self._get_player_ifaces(bus, name)
                        status_var = await props.call_get("org.mpris.MediaPlayer2.Player", "PlaybackStatus")
                        status = str(status_var.value)

                        meta_var = await props.call_get("org.mpris.MediaPlayer2.Player", "Metadata")
                        meta = meta_var.value or {}
                        title = meta.get("xesam:title").value if "xesam:title" in meta else None
                        artists_val = meta.get("xesam:artist").value if "xesam:artist" in meta else None
                        artist = ", ".join(artists_val) if isinstance(artists_val, list) and artists_val else None
                        album = meta.get("xesam:album").value if "xesam:album" in meta else None
                        art_uri = meta.get("mpris:artUrl").value if "mpris:artUrl" in meta else None
                        player_short = name.replace("org.mpris.MediaPlayer2.", "").split(".")[0]

                        if status == "Playing":
                            self._active_bus_name = name
                            res = MediaStatus(
                                playing=True,
                                player=player_short,
                                title=str(title) if title else None,
                                artist=str(artist) if artist else None,
                                album=str(album) if album else None,
                                artwork_uri=str(art_uri) if art_uri else None,
                            )
                            if self.health:
                                self.health.record_ok((time.perf_counter() - t0) * 1000.0, f"playing={player_short}")
                            return res
                        elif fallback_paused is None and title:
                            self._active_bus_name = name
                            fallback_paused = MediaStatus(
                                playing=False,
                                player=player_short,
                                title=str(title),
                                artist=str(artist) if artist else None,
                                album=str(album) if album else None,
                                artwork_uri=str(art_uri) if art_uri else None,
                            )
                    except Exception:
                        self._player_cache.pop(name, None)
                        continue

                if fallback_paused is not None:
                    if detect_raw_audio and raw_audio_active:
                        return MediaStatus(playing=True, player="audio", title="Audio Playing")
                    if self.health:
                        self.health.record_ok((time.perf_counter() - t0) * 1000.0, f"paused={fallback_paused.player}")
                    return fallback_paused
            except Exception as exc:
                self._bus = None
                if self.health:
                    self.health.record_error(str(exc))

        if detect_raw_audio and raw_audio_active:
            return MediaStatus(playing=True, player="audio", title="Audio Playing")

        if self.health:
            self.health.record_ok((time.perf_counter() - t0) * 1000.0, "idle")
        return MediaStatus(playing=False)

    async def control(self, action: str) -> bool:
        """Send PlayPause, Next, or Previous to the active MPRIS player."""
        method_map = {
            "play_pause": "play_pause",
            "next": "next",
            "previous": "previous",
        }
        method = method_map.get(action)
        if not method or not self._active_bus_name:
            return False
        bus = await self._ensure_bus()
        if not bus:
            return False
        try:
            _, player = await self._get_player_ifaces(bus, self._active_bus_name)
            await getattr(player, f"call_{method}")()
            return True
        except Exception:
            self._player_cache.pop(self._active_bus_name, None)
            return False
