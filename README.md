# The Thing

A lightweight, USB-first desk companion for your Android phone (connected via `adb`).
"The Thing" lives inside a custom 30fps pixel-art room modelled after your desk setup, walking between stations and reacting in real time to your Ubuntu Linux laptop.

## Architecture & Telemetry (v2.0)

- **Layered Animation State Resolver (`daemon/state_engine.py`)**: Coexisting animation dimensions (`base`, `accessory_override`, `overlay`, `objects`, `environment`, `reaction`) with hysteresis and dwell smoothing so coding, music, thermals, notifications, and weather layer naturally without flicker.
- **Zero-Subprocess Core Telemetry (`daemon/watchers/system_telemetry.py`)**: Direct `/proc` (`stat`, `meminfo`, `vmstat`, `diskstats`, `net/dev`, `pressure/{cpu,io,memory}`) and `/sys/class/{hwmon,thermal}` reads on tiered intervals (1s/2s/3s).
- **Event-Driven Subsystems**:
  - **Power & Session (`daemon/watchers/power.py`)**: UPower + `systemd-logind` (`PrepareForSleep`, `PrepareForShutdown`) over D-Bus + sysfs fallback.
  - **Connectivity (`daemon/watchers/connectivity.py`)**: NetworkManager D-Bus signals (Wi-Fi, Ethernet, VPN, captive portal) + async TCP latency checks.
  - **Hardware & Bluetooth (`daemon/watchers/hardware.py`)**: `udevadm monitor` for USB/DRM external monitors + BlueZ D-Bus for Bluetooth audio/devices.
  - **Audio & Media (`daemon/watchers/audio.py`, `media.py`)**: Event-driven `pactl subscribe` for PipeWire streams, mic active/mute, output device, and volume + cached MPRIS D-Bus proxies.
  - **Notifications (`daemon/watchers/notifications.py`)**: Native D-Bus `BecomeMonitor` on `org.freedesktop.Notifications`.
  - **GNOME Wayland (`gnome-extension/the-thing-bridge@thething.local`, `daemon/watchers/gnome.py`)**: Session D-Bus bridge for active app category, workspace, fullscreen, lock/unlock, and idle detection (never transmits window titles), plus native `ScreenSaver` and `Mutter.IdleMonitor` D-Bus fallback.
  - **Developer Workflow (`daemon/watchers/dev_hooks.py`)**: Local `0600` Unix socket (`$XDG_RUNTIME_DIR/the-thing-hooks.sock`) for Git hooks, Bash/Zsh shell hooks (`scripts/shell_hook.zsh`, `scripts/shell_hook.bash`), and build/test wrapper (`scripts/tt-run`), plus periodic Git status reconciliation.
  - **Filesystem (`daemon/watchers/filesystem.py`)**: Debounced directory watcher with noisy-dir exclusions and download completion detection.
  - **Antigravity (`daemon/watchers/antigravity.py`)**: `mtime`+`size` cached transcript watcher for `working`, `approval_needed`, and tool phases.
  - **Weather & Time (`daemon/watchers/weather.py`)**: 30-minute cached `ipwho.is` + `open-meteo.com` weather and dawn/day/sunset/night sky gradients.
- **Delta WebSocket Transport (`daemon/main.py`)**: Broadcasts over `adb reverse tcp:27190 tcp:27190` only on meaningful state/telemetry deltas (plus 15s keepalive).

## Quick Start

### 1. Start the Linux Daemon
```bash
systemctl --user status the-thing.service
systemctl --user restart the-thing.service
journalctl --user -u the-thing.service -f
```

Run diagnostics against the live daemon:
```bash
cd /home/surajwork/Coding/misc/the-thing
.venv/bin/python -m daemon.main --diagnostics
```

### 2. Optional Shell & Build Hooks
Add to `~/.zshrc` (or `~/.bashrc`):
```bash
source /home/surajwork/Coding/misc/the-thing/scripts/shell_hook.zsh
```
Wrap any build or test command explicitly:
```bash
./scripts/tt-run build ./gradlew assembleDebug
./scripts/tt-run test pytest -q
```

### 3. Enable GNOME Shell Extension (Wayland)
Symlinked at `~/.local/share/gnome-shell/extensions/the-thing-bridge@thething.local`. After logging out/in on Wayland:
```bash
gnome-extensions enable the-thing-bridge@thething.local
```

### 4. Build & Install the Android App
```bash
cd /home/surajwork/Coding/misc/the-thing/android
./gradlew installDebug
```

## Testing & Architecture Docs
Run the unit test suite:
```bash
cd /home/surajwork/Coding/misc/the-thing
.venv/bin/python -m unittest tests/test_daemon.py -v
```
See [docs/ARCHITECTURE_AUDIT.md](docs/ARCHITECTURE_AUDIT.md), [docs/TELEMETRY_ARCHITECTURE.md](docs/TELEMETRY_ARCHITECTURE.md), and [docs/PERFORMANCE_AND_LANGUAGE_EVALUATION.md](docs/PERFORMANCE_AND_LANGUAGE_EVALUATION.md).
