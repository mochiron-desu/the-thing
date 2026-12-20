# The Thing: Normalized Telemetry & Animation Architecture

**Schema Version:** `2.0` (backward-compatible with `ThingState` v1 fields)

## Living Room P0

The Android renderer exposes `WorldClock` and seeded `Rng` primitives plus a headless `Room.render(...)` entry point for repeatable frame simulations. These are app-side foundations and do not change the WebSocket schema. A debug-only broadcast receiver accepts `set_time`, `clear_time`, `set_weather`, `clear_weather`, `freeze`, `overlay`, and `screenshot` commands. The screenshot is written to the app-private file `the-thing-debug.png`.

The LED board derives its label from the current primary state so urgent labels override ambient ticker text. Sleeping forces the moonlit night palette and shows a dim `ZZZ` marquee.

P1 adds a 52-color named material palette, shared 3x5 glyphs, pixel-stepped HUD panels and edge glow, lower-chroma curtains, and room set dressing. The contribution calendar is a fixed visual sample until the additive `activity_35d` field arrives in P2. These changes remain Android-side and leave schema `2.0` unchanged.

---

## 1. Three-Layer Data Model

Collectors never drive Android animations directly. They emit into three distinct stores:

1. **Telemetry (`TelemetrySnapshot`)**: Continuous numerical measurements sampled on tiered intervals (CPU %, per-core %, freq MHz, coretemp C, RAM %, swap %, PSI `some avg10` for cpu/io/memory, disk read/write KB/s, net rx/tx KB/s, battery %, energy rate W, latency ms).
2. **Events (`NormalizedEvent`)**: Bounded ring buffer (`maxlen=128`) of discrete occurrences:
   ```json
   {
     "schema": "2.0",
     "id": "uuid4",
     "type": "git.commit | usb.connected | build.failed | notif.received | ...",
     "source": "git | udev | build | notifications | ...",
     "ts": 1797616441.12,
     "priority": 50,
     "ttl_sec": 6.0,
     "correlation_id": null,
     "data": {}
   }
   ```
3. **Derived States (`DerivedStates`)**: Hysteresis-filtered conditions computed from telemetry + events (e.g. `thermal_warning`, `memory_pressure`, `io_pressure`, `cpu_high`, `network_disconnected`, `battery_critical`, `deep_focus`, `agent_waiting`, `repo_dirty`).

---

## 2. Capability Discovery & Collector Lifecycle

At startup, `CapabilityRegistry` probes:
- Kernel paths: `/proc/pressure/{cpu,io,memory}`, `/sys/class/hwmon/*`, `/sys/class/thermal/*`, `/sys/class/power_supply/*`.
- D-Bus system services: `org.freedesktop.UPower`, `org.freedesktop.NetworkManager`, `org.bluez`, `org.freedesktop.UDisks2`, `org.freedesktop.login1`.
- D-Bus session services: `org.gnome.Shell`, `org.gnome.ScreenSaver`, `org.gnome.Mutter.IdleMonitor`, `org.freedesktop.Notifications`, `org.mpris.MediaPlayer2.*`.
- Local tools/binaries: `adb`, `pactl`/`pw-dump`, `git`.

Each collector implements a supervised `BaseCollector` contract:
- Independent `asyncio.Task` with exponential backoff (`1s -> 2s -> 4s ... max 60s`) on failure.
- Bounded diagnostics (`last_ok_ts`, `last_error`, `error_count`, `event_count`, `avg_latency_ms`, `available`).
- Graceful disablement when hardware/service is absent (e.g. missing fan RPM sensor).
- Hot-reloadable config without restarting unaffected collectors.

---

## 3. Tiered Sampling & Event-Driven Strategy

| Collector | Mechanism | Interval / Trigger |
|---|---|---|
| CPU, RAM, Swap, Disk, Net | Direct `/proc/{stat,meminfo,vmstat,diskstats,net/dev}` | `1.0s` (disk/net `1.5s`) |
| PSI & Thermals | Direct `/proc/pressure/*` + `/sys/class/hwmon` | `2.0s` PSI / `3.0s` thermal |
| Battery & Power | UPower D-Bus signals + sysfs fallback | Event-driven + `15s` reconcile |
| NetworkManager | D-Bus `PropertiesChanged` / `StateChanged` + async TCP ping | Event-driven + `10s` latency |
| USB / Android | `udevadm monitor` / pyudev netlink + `adb` on USB change | Event-driven (`30s` reconcile) |
| BlueZ | D-Bus `org.bluez` `PropertiesChanged` / `InterfacesAdded` | Event-driven |
| PipeWire / Audio | Supervised `pactl subscribe` event stream (reads state only on change) | Event-driven |
| MPRIS Media | Cached `dbus-next` proxies + `PropertiesChanged` / `NameOwnerChanged` | Event-driven |
| Notifications | `dbus-next` `BecomeMonitor` / `AddMatch` on session bus | Event-driven |
| GNOME Wayland | Dedicated GNOME Shell 46 extension over session D-Bus (`org.thething.GnomeBridge`) | Event-driven |
| Git / Shell / Build | Native Git hooks, Zsh/Bash `preexec`/`precmd` Unix socket, build wrappers | Event-driven + `15s` git check |
| Filesystem | `watchdog` (inotify) with debounce & noisy-dir exclusions | Event-driven |
| Antigravity | `mtime`+`size` short-circuit on `presence/*.lock` & `transcript.jsonl` | `1.0s` stat check |
| Weather | Open-Meteo + ipwho.is (`asyncio.to_thread`) | `30m` cache |

The additive `weather` payload includes condition, temperature, local sunrise/sunset minutes, `wind_speed_kmh`, `wind_dir_deg`, and raw WMO `weather_code`. Missing wind fields remain null, so older daemons and offline weather retain Android defaults.

---

## 4. Layered Animation State Resolver (7 Dimensions)

Instead of a single mutually exclusive state, the backend resolves and emits a `layers` object alongside backward-compatible v1 fields (`primary_state`, `mood_text`, `system`, `media`, `antigravity`, `notification`, `weather`):

1. **Base Activity (`base`)**: `idle | coding | approval | call | media_chill | sleeping | terminal | browser | build_running | testing | reading`.
2. **Character Movement (`movement`)**: `station | walking | hopping | pacing`.
3. **Character Accessory (`accessory_override`)**: `none | headphones | headset | goggles | disguise_vpn | amber_flag`.
4. **Character Overlay (`overlay`)**: `none | sweat | shiver | papers_clutter | music_notes | tired`.
5. **Object Animation (`objects`)**: `screen_mode`, `code_speed`, `desk_clutter` (0..3), `fan_spin`, `router_ok`, `phone_glow`, `second_monitor`, `usb_device`, `parcel_state`, `charging_led`.
6. **Environmental Animation (`environment`)**: `weather`, `is_day`, `hour`, `lightning`, `heat_shimmer`, `dim_lights`, `confetti`.
7. **Temporary Reaction (`reaction`)**: Priority-ranked, TTL-expiring overlay (`id`, `type`, `label`, `ttl_sec`, `expires_at`) for discrete events (`git.commit`, `build.passed`, `build.failed`, `usb.connected`, `download.complete`, `notif.received`) that plays briefly and restores the underlying base activity cleanly.

### Anti-Flicker Controls
- **Hysteresis**: e.g., `cpu_high` activates at `>= 80%` and clears at `< 68%`; `thermal_warning` activates at `>= 82C` and clears at `< 74C`.
- **Cooldowns & Debouncing**: Minimum 2.0s dwell time before switching `base` activity unless interrupted by high-priority `approval_needed` or `on_call`.
- **Delta Broadcasting**: WebSocket sends updates only when `layers`, `primary_state`, `reaction`, or quantized telemetry (`>=1%` CPU/RAM/batt or `>=1C`) changes, plus a 15s keepalive heartbeat.

### Additive `senses` Block (Schema 2.0)

Emitted alongside existing fields for the living-room engine (old clients ignore it, new clients default missing fields):
- Weather: `wind_speed_kmh`, `wind_dir_deg`, `weather_code` (WMO), `is_day`, `sunrise` (`HH:MM`), `sunset` (`HH:MM`).
- Session & Git: `session_minutes` (resets after `life.session_idle_reset_min`, default `2.0` min), `build_fail_streak`, `commits_today`, `activity_35d` (35-day commit counts across watched repos, refreshed every 15 min).
- Agent: `agent_phase` (`thinking | reading | editing | running | waiting | idle`).
- Fingerprint quantization: `session_minutes` per whole minute, `wind_speed_kmh` per 5 km/h bucket, all other fields on change.

---

## 5. Language Evaluation Plan

Before committing to any language migration, Phase 3 benchmarks the optimized event-driven Python daemon against an equivalent compiled Rust prototype (`rustc 1.100.0`) covering `/proc` + `/sys` + PSI + WebSocket + event loop on this exact host.
