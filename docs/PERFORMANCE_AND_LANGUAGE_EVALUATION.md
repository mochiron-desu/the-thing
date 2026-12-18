# Performance & Language Evaluation

**Date:** 2026-12-18  
**Host:** Ubuntu 24.04 (`Linux 7.0.0-44-generic x86_64`), Python 3.12, Rust `rustc 1.100.0` (Go is not installed on the host).

---

## 1. Why the Baseline Daemon Used ~2.5% CPU

Observed baseline on `the-thing.service` over 24 minutes:
- **CPU:** `1m 3.79s` (`~2.5%` continuous)
- **RSS Memory:** `33.4 MB` (`22.0 MB` cgroup)

Root cause analysis showed the CPU overhead came from **architecture, not Python**:
1. Spawning `pactl list sink-inputs`, `pactl list source-outputs`, and `gdbus call ... org.gnome.ScreenSaver.GetActive` every 1.0s (~3 process forks/sec).
2. Spawning `adb devices` every 3.0s.
3. Calling D-Bus XML `bus.introspect(...)` on every MPRIS player every 1.0s.
4. Broadcasting full JSON payloads over WebSocket at 1 Hz even when idle.

---

## 2. Measured Equivalent Workload: Python vs Rust

Both implementations executed 1,000 iterations reading `/proc/stat`, `/proc/meminfo`, `/proc/vmstat`, `/proc/diskstats`, `/proc/net/dev`, `/proc/pressure/{cpu,io,memory}`, and all `/sys/class/hwmon/hwmon*/temp*_input` files on this exact host:

| Metric | Python 3.12 | Rust 1.100.0 (`-O`) |
|---|---|---|
| 1,000x `/proc` + `/sys` reads | `4,402.65 ms` | `3,202.89 ms` |
| Time per 1 Hz tick | `4.40 ms` (`0.44%` of 1 core) | `3.20 ms` (`0.32%` of 1 core) |
| Idle RSS Memory | `21.05 MB` | `2.06 MB` (bare binary; ~6-10 MB with tokio/zbus/ws) |
| Threads | `1` (event loop) | `1` (or tokio worker pool) |

### Key Finding
Reading `hwmon` thermal sensors and `/proc` is **kernel-bound** (sysfs/EC reads), not interpreter-bound. Replacing Python with Rust saves only `1.2 ms/sec` (`0.12%` CPU) and `~15-25 MB` RAM, whereas eliminating per-second subprocess forks and D-Bus XML introspection saves `~2.0%+` CPU immediately.

---

## 3. Language Comparison Matrix

| Criterion | Python (`asyncio` + `dbus-next`) | Rust (`tokio` + `zbus`) | Go (`godbus` + `fsnotify`) |
|---|---|---|---|
| CPU at 1 Hz + D-Bus signals | `< 0.5%` | `< 0.4%` | `< 0.4%` |
| Memory footprint | `~22-35 MB` | `~6-12 MB` | `~10-18 MB` |
| D-Bus / MPRIS / UPower / NM / BlueZ | Mature (`dbus-next` already installed) | Strong (`zbus`) | Good (`godbus`) |
| Host toolchain readiness | `.venv` ready | `rustc`/`cargo` installed, crates require download | Not installed |
| Dev velocity & hot-reload | Very high | Slow compile/test cycle | Moderate |

---

## 4. Decision: Retain Python + Native JS GNOME Extension

**Recommendation:** **Retain Python** for `daemon/` and eliminate all recurring subprocess polling via:
- Direct `/proc` and `/sys` reads in Python (no `pactl`/`gdbus` polling).
- Native `dbus-next` signal subscriptions for Notifications, MPRIS, UPower, NetworkManager, BlueZ, and `systemd-logind`.
- Supervised `pactl subscribe` event stream for PipeWire changes.
- Event-driven `udevadm monitor` + `adb` sync only on USB device changes.
- Native **GNOME Shell 46 extension (JavaScript)** for Wayland active app, workspace, fullscreen, idle, and screen-lock events over session D-Bus.

If RSS ever needs to drop below 10 MB in the future, only the `/proc` sampler would ever warrant a Rust helper, and current measurements show that is unnecessary on this laptop.
