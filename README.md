# The Thing

A lightweight, USB-first desk companion for your Android phone (connected via `adb`).
"The Thing" lives inside a custom 30fps pixel-art room modelled after your desk setup, walking between stations and reacting in real time to your Linux laptop.

## Features

- **Real-Time Laptop Status & Overlapping States:**
  - **On Call** (`mic_active` via PipeWire/PulseAudio): Sits in the chair wearing a headset with a blinking `ON AIR` indicator.
  - **Waiting for Approval** (Antigravity CLI/IDE heuristic): Hops to the desk waving an amber `!` flag.
  - **Teams / Desktop Notifications** (`org.freedesktop.Notifications` over D-Bus): Pulses the phone stand on the desk and pops a notification bubble.
  - **Antigravity Working** (`~/.gemini/antigravity*` `presence/*.lock` & `transcript.jsonl`): Hops onto the desk and types at the laptop while code scrolls on screen.
  - **Media Playing** (MPRIS over D-Bus + `pactl` fallback): Overlaps cleanly with coding/idle states (keeps headphones on + mini equalizer on the laptop screen) and includes Play/Pause/Next/Previous controls.
  - **Sleeping / Overheated / Idle:** Naps on the purple beanbag when the laptop locks, sweats when CPU spikes, or calmly cycles through idle behaviors (sipping chai at the desk, stretching on the rug, watching the balcony lights, jamming under the guitar).
- **Dynamic Weather, Time & Location:**
  - Auto-detects approximate city & live weather (`ipwho.is` + `open-meteo.com`, cached every 30 minutes) and renders drifting clouds, rain, lightning storms, fog, snow, or twinkling stars + shooting stars outside the balcony curtains, with dawn/day/sunset/night sky gradients.
- **Auto-Start & Auto-Launch:**
  - Runs as a `systemd --user` service (`the-thing.service`) on laptop startup, automatically maintains `adb reverse tcp:27190 tcp:27190`, and launches the Android app once whenever your phone connects over USB.
- **In-App Customization:**
  - Tap the gear icon on the phone to change character palettes, accessories (`none`, `beanie`, `glasses`, `sprout`, `crown`), room lighting theme, OLED burn-in shift, vitals display, and preview any state live.

## Quick Start

### 1. Start the Linux Daemon
Manual run:
```bash
cd /home/surajwork/Coding/misc/the-thing
./scripts/start.sh
```

Or manage the `systemd --user` service:
```bash
systemctl --user status the-thing.service
systemctl --user restart the-thing.service
journalctl --user -u the-thing.service -f
```

### 2. Build & Install the Android App
```bash
cd /home/surajwork/Coding/misc/the-thing/android
./gradlew installDebug
```

## Configuration
Edit [`config.yaml`](config.yaml) for polling intervals, `adb_auto_reverse` / `adb_auto_launch`, Antigravity watch directories & approval stall thresholds, notification app/keyword filters, and high-CPU thresholds. Changes are hot-reloaded by the daemon.
