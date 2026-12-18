# The Thing: Architecture & Baseline Audit

**Date:** 2026-12-18  
**Host Environment:** Ubuntu 24.04 (`Linux 7.0.0-44-generic x86_64`), GNOME Shell 46.0 on Wayland (`XDG_SESSION_TYPE=wayland`), Python 3.12, Rust 1.100.0 (`cargo 1.100.0`).

---

## 1. Repository Structure

```text
the-thing/
├── config.yaml                         # Hot-reloadable YAML configuration
├── README.md                           # Project documentation
├── scripts/
│   └── start.sh                        # Creates .venv if missing and execs daemon.main
├── daemon/
│   ├── main.py                         # Asyncio WebSocket server (ws://127.0.0.1:27190) + 1s poll loop
│   ├── config.py                       # ConfigStore with mtime polling & _deep_merge
│   ├── adb_bridge.py                   # AdbBridge: `adb devices`, `adb reverse`, auto-launch
│   ├── state_engine.py                 # Single-state priority resolver (`build_state_payload`)
│   ├── requirements.txt                # websockets>=13.0, PyYAML>=6.0, dbus-next>=0.2.3, psutil>=6.0.0
│   └── watchers/
│       ├── antigravity.py              # Polls presence/*.lock + transcript.jsonl tail
│       ├── media.py                    # Polls MPRIS via D-Bus + `pactl list sink-inputs` fallback
│       ├── notifications.py            # Spawns `dbus-monitor --session` for org.freedesktop.Notifications
│       ├── system.py                   # psutil CPU/RAM/battery + `pactl` mic + `gdbus` ScreenSaver
│       └── weather.py                  # 30-min cached IP geolocation (ipwho.is) + Open-Meteo
└── android/                            # Native Kotlin + Jetpack Compose app (`com.thething.app`)
    └── app/src/main/java/com/thething/app/
        ├── MainActivity.kt
        ├── model/ThingState.kt         # Kotlinx Serialization DTOs + ThingCustomization
        ├── net/ThingSocketClient.kt    # OkHttp WebSocket client (`ws://127.0.0.1:27190`)
        ├── engine/
        │   ├── PixelBuffer.kt          # Software 216x100 ARGB pixel buffer
        │   ├── Room.kt                 # Pre-baked room layers, weather sky, stations
        │   ├── ThingCharacter.kt       # Procedurally rigged pixel character + poses
        │   └── SceneBrain.kt           # 30 FPS autonomous navigation, blinking, idle cycling
        └── ui/
            ├── ThingScreen.kt          # 30 FPS Compose host + HUD + media controls + customizer
            ├── CustomizerSheet.kt      # Palette, accessory, theme, state preview sheet
            ├── PixelRoom.kt            # Legacy unused Canvas room (superseded by engine/Room.kt)
            ├── PixelCanvas.kt          # Legacy sprite renderer
            └── PixelSprites.kt         # Legacy sprite bitmaps + active `PixelPalettes`
```

---

## 2. Baseline Resource Usage (Observed)

Measured on `the-thing.service` (`systemd --user`, running 24 minutes with 1 connected Pixel 7a over ADB):

| Metric | Observed Value | Notes |
|---|---|---|
| Resident Memory (RSS) | `33.4 MB` (`22.0 MB` cgroup, `27.4 MB` peak) | `python -m daemon.main` + `dbus-monitor` child |
| Continuous CPU | `~2.5%` (`1m 3.79s` CPU over `24m` uptime) | Driven by 1 Hz subprocess spawning and D-Bus introspection |
| Threads (`nlwp`) | `2` (Python) + `1` (`dbus-monitor`) | Total 3 tasks in cgroup |
| Child Processes | Persistent `dbus-monitor`, plus 3-4 short-lived spawns/sec | `pactl` (x2/s), `gdbus` (1/s), `adb` (every 3s) |
| WebSocket Broadcast Rate | `1 Hz` unconditional full JSON snapshot | Broadcasts even when state is completely unchanged |

---

## 3. Audit Findings

### Reusable Functionality
1. **ADB Reverse & Auto-Launch (`daemon/adb_bridge.py`)**: Cleanly tracks connected serials, maintains `adb reverse tcp:27190 tcp:27190`, and launches `com.thething.app/.MainActivity` once per USB attach.
2. **Antigravity Transcript Inspector (`daemon/watchers/antigravity.py`)**: Reads only the last 16 KB of active `transcript.jsonl` files referenced by `presence/*.lock` and distinguishes `working` vs `approval_needed`.
3. **Weather & Time-of-Day (`daemon/watchers/weather.py`)**: Non-blocking `asyncio.to_thread` fetch with 30-minute cache and 2-minute failure backoff.
4. **Config Hot-Reload (`daemon/config.py`)**: Clean `_deep_merge` preserving defaults.
5. **Android 30 FPS Engine (`engine/PixelBuffer.kt`, `Room.kt`, `ThingCharacter.kt`, `SceneBrain.kt`)**: Decoupled 30 FPS software pixel renderer with smooth walking, hopping, blinking, and overlapping `headphonesOn` / `phoneAlert` / `weather` layers.

### Bottlenecks & Defects Identified
1. **High-Frequency Subprocess Spawning (Primary CPU Sink)**:
   - `daemon/watchers/system.py`: Spawns `pactl list source-outputs` and `gdbus call ... org.gnome.ScreenSaver.GetActive` every 1.0s.
   - `daemon/watchers/media.py`: Spawns `pactl list sink-inputs` every 1.0s whenever MPRIS is idle/paused.
   - `daemon/adb_bridge.py`: Spawns `adb devices` every 3.0s even when no USB topology change occurred.
2. **Repeated D-Bus XML Introspection (`daemon/watchers/media.py`)**:
   - Every 1.0s, `MediaWatcher.poll()` calls `bus.introspect("org.freedesktop.DBus", ...)` and `bus.introspect(name, "/org/mpris/MediaPlayer2")` for each MPRIS player instead of caching proxies or subscribing to `PropertiesChanged` / `NameOwnerChanged` signals.
3. **Redundant `dbus-monitor` Subprocess (`daemon/watchers/notifications.py`)**:
   - Spawns `dbus-monitor` and parses text output with regex instead of using `dbus-next` (`AddMatch` / `BecomeMonitor`) on the existing session bus.
4. **Filesystem Redundancy (`daemon/watchers/antigravity.py`)**:
   - Globs `presence/*.lock` and re-reads/parses `transcript.jsonl` every 1.0s even when file `mtime` and `size` are unchanged.
5. **Unconditional WebSocket Broadcasts (`daemon/main.py`)**:
   - Serializes and sends the full state JSON every 1.0s regardless of whether any field changed.
6. **Single-State Priority Bottleneck (`daemon/state_engine.py`)**:
   - Collapses everything into 8 mutually exclusive `primary_state` values (`on_call`, `approval_needed`, `teams_notif`, `working`, `media`, `sleeping`, `overheated`, `idle`), with only ad-hoc overlap (`media.playing` + `working` on Android).
   - No hysteresis, cooldowns, or temporary reaction expiry beyond `bubble_ttl_sec`.
7. **Dead Code in Android (`android/.../ui/PixelRoom.kt`, `PixelCanvas.kt`)**:
   - `PixelRoomBackdrop` is unused since `ThingScreen.kt` switched to `engine/Room.kt`.

---

## 4. Host Capability Probe (Verified)

- **Kernel Interfaces**: `/proc/pressure/{cpu,io,memory}`, `/proc/{stat,meminfo,vmstat,diskstats,net/dev}`, `/sys/class/power_supply/{ADP0,BAT0,hidpp_battery_11}`, `/sys/class/hwmon/hwmon0..5` (`coretemp` 9 sensors, `nvme` 2 sensors, `acpitz` 1 sensor; **0 fan RPM sensors exposed**), `/sys/class/thermal/thermal_zone0..8`.
- **System D-Bus Services**: `org.freedesktop.UPower`, `org.freedesktop.NetworkManager`, `org.bluez`, `org.freedesktop.UDisks2`, `org.freedesktop.login1`.
- **Session D-Bus Services**: `org.gnome.Shell`, `org.gnome.ScreenSaver`, `org.gnome.Mutter.IdleMonitor`, `org.gnome.Mutter.DisplayConfig`, `org.freedesktop.Notifications`, `org.mpris.MediaPlayer2.*`.
- **Audio**: PipeWire + `pactl` / `pw-dump` available.
