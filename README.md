# The Thing

A lightweight, USB-first desk companion for an Android phone connected via `adb`.
**The Thing** lives inside a custom 30fps `216x100` pixel-art room modeled after your real desk setup, walking and hopping between stations and reacting in real time to your Ubuntu Linux laptop, Antigravity AI sessions, Tailscale peer mesh nodes, media, notifications, background workloads, weather, and daily hydration schedule.

---

## Table of Contents

1. [System Overview](#1-system-overview)
2. [Primary States & Priority Resolution](#2-primary-states--priority-resolution)
3. [Character Poses & Procedural Rigging](#3-character-poses--procedural-rigging)
4. [The Pixel Room & Interactive Props](#4-the-pixel-room--interactive-props)
5. [Laptop & External Mesh Monitor Screen Modes](#5-laptop--external-mesh-monitor-screen-modes)
6. [Idle Behaviors & Long-Idle Background Activity Showcase](#6-idle-behaviors--long-idle-background-activity-showcase)
7. [Telegram-Antigravity-Connector Mesh Integration](#7-telegram-antigravity-connector-mesh-integration)
8. [Daily Hydration / Water Reminder System](#8-daily-hydration--water-reminder-system)
9. [OLED Sleep Dimming, Trigger Wake & Screen Border Glows](#9-oled-sleep-dimming-trigger-wake--screen-border-glows)
10. [Classic 8-Bit Chiptune Sound Synthesizer](#10-classic-8-bit-chiptune-sound-synthesizer)
11. [Customization, Palettes, Accessories & Themes](#11-customization-palettes-accessories--themes)
12. [Linux Daemon Watchers & Telemetry Architecture](#12-linux-daemon-watchers--telemetry-architecture)
13. [ADB Bridge & Auto-Recovery](#13-adb-bridge--auto-recovery)
14. [WebSocket Protocol & Commands](#14-websocket-protocol--commands)
15. [Configuration Reference (`config.yaml`)](#15-configuration-reference-configyaml)
16. [Quick Start, Hooks & Testing](#16-quick-start-hooks--testing)

---

## 1. System Overview

The project consists of three parts:
- **`daemon/` (Python 3.12 async Linux daemon)**: Collects zero-subprocess `/proc` + `/sys` telemetry and subscribes to D-Bus, PipeWire, udev, Antigravity transcripts, filesystem events, developer Unix-socket hooks, weather, daily hydration schedules, and the local `telegram-antigravity-connector` peer mesh API. Broadcasts compact delta-fingerprinted JSON state over `ws://127.0.0.1:27190`.
- **`android/` (Kotlin + Jetpack Compose + custom software `PixelBuffer` engine)**: Connects to `ws://127.0.0.1:27190` over `adb reverse`, renders a crisp nearest-neighbor `216x100` pixel scene at 30fps with Bayer-dithered lighting, rigged procedural character animation, HUD overlays, OLED burn-in protection, automatic sleep dimming, pulsing edge-glow alerts, and synthesized 8-bit chiptune audio.
- **`gnome-extension/` & `scripts/`**: Optional GNOME Wayland Shell extension (`org.thething.GnomeBridge`) and shell/build hooks (`shell_hook.zsh`, `shell_hook.bash`, `tt-run`) for instant developer workflow telemetry.

---

## 2. Primary States & Priority Resolution

`LayeredStateResolver` (`daemon/state_engine.py`) resolves live telemetry into both a primary state and a 7-dimension layered model (`base`, `accessory_override`, `overlay`, `objects`, `environment`, `reaction`) so states like coding + listening to music + high thermals + rainy weather coexist naturally without flicker.

Primary states resolve in strict priority order:

| Priority | `primary_state` | Trigger Condition | Badge Color | What Happens |
|---|---|---|---|---|
| 1 | `on_call` | Microphone active (`snap.mic_active`) | Red (`#EF4444`) | Sits in the office chair wearing a headset with mic boom and blinking red ON AIR pixel; laptop shows dual video-call tiles. |
| 2 | `approval_needed` | Antigravity waiting for user input/approval | Amber (`#F59E0B`) | Hops onto the desk waving an alert `!` flag; screen borders pulse amber; 8-bit double-beep repeats every 5s until resolved. |
| 3 | `teams_notif` | Priority desktop notification (`Teams`, `Slack`, `Chrome`, `Thunderbird`) | Indigo (`#818CF8`) | Stands by the desk phone stand as the mini phone screen pulses indigo; plays 8-bit notification chirp; dismissable from HUD. |
| 4 | `sleeping` | Laptop screen locked (`snap.screen_locked`) or suspending (`snap.system_suspending`) | Slate (`#64748B`) | Curls up on the purple beanbag breathing slowly with floating `Z` glyphs; room switches to moonlight; mobile screen dims (`0.01f` brightness + `88%` black OLED scrim). |
| 5 | `water_reminder` | Scheduled daytime hydration slot due (while unlocked & not on a call) | Aqua (`#38BDF8`) | Stands beside the steel water bottle holding up a cyan water glass with rising droplets; screen borders pulse aqua; 8-bit water droplet arpeggio repeats every 5s; 1-tap dismiss. |
| 6 | `working` | Antigravity working, or build/test running via hooks | Emerald (`#10B981`) | Stands on the desk typing at the mechanical keyboard; laptop scrolls syntax-highlighted code scaled to live CPU load. |
| 7 | `media` | Media playing via MPRIS or raw PipeWire audio stream | Palette Accent | Jams on the floor under the wall-hung sunburst guitar wearing headphones with floating music notes; laptop shows a 9-band spectrum equalizer. |
| 8 | `overheated` | Hysteresis-filtered CPU load or CPU temperature above threshold (`80%` / `80°C`) | Orange (`#F97316`) | Stands by the chair with dizzy red eyes and falling sweat drop; heat shimmer rises above the laptop; laptop flashes thermal warning bar. |
| 9 | `idle` | Default calm desk state | Palette Accent | Rotates calmly every 28s across room stations, or switches into the Background Activity Showcase when you step away (`user_idle`). |

**Overlapping state support:** If media is playing while `working`, `approval_needed`, or `teams_notif` is active, The Thing keeps its headphones on, a mini 3-bar equalizer plays in the corner of the laptop code screen, and `♪` appends to the speech bubble.

---

## 3. Character Poses & Procedural Rigging

`ThingCharacter.kt` renders a procedurally rigged pixel character directly into `PixelBuffer` (no static sprite sheets in the active engine) with sub-pixel sine breathing, directional leg stride, foot lift, tail wagging, natural blinking every ~3.5s, directional eye gaze (`lookOffset`), and elevation hop arcs (`Pose.HOP`).

| Pose | Visual & Animation Details |
|---|---|
| `IDLE` | Gentle vertical breathing (`sin(t * 2.6)`), crisp `2x2` eyes with `1px` white specular sparkle, soft tail sway. |
| `WALK` | Directional stride cycle (`walkPhase`), alternating foot lift, counter-swinging stubby arms, eyes shifted toward travel direction. |
| `HOP` | Parabolic jump arc (`sin(p * PI) * 10px`) used whenever climbing onto or hopping off the desk (`y=58`), office chair (`y=75`), or beanbag (`y=84`). |
| `WORK` | Rapid alternating typing arms (`12Hz`) reaching toward the mechanical keyboard, facing left toward the laptop. |
| `APPROVAL` | Energetic bounce, right arm waving upward with a floating amber `!` glyph above the head. |
| `WATER` | Bouncing beside the steel water bottle, holding up a cyan water tumbler (`#38BDF8` fill + `#7DD3FC` rim) with rising `DROP_GLYPH` water droplets. |
| `CALL` | Seated in the mesh chair wearing full headband + ear-cup headset, silver mic boom, and blinking red `2x2` ON AIR indicator. |
| `MUSIC` | Bouncing to the beat (`5.2 rad/s`), fast tail wag (`10 rad/s`), headphones on, floating `NOTE_GLYPH` musical notes. |
| `CHAI` | Seated in the office chair holding a warm ceramic chai mug (`#9C6B3E` brew) with rising translucent steam pixels (desk mug disappears while held). |
| `STRETCH` | Smooth inhale, hold, and relax cycle (`stretchAmt`): volume-preserving vertical stretch (taller and slightly narrower), chunky `2px` outlined arms reaching skyward outside the ears with a peak wiggle, and satisfied `^ ^` eyes. |
| `WINDOW` | Faces right toward the balcony gap (`lookOffset = 1`), watching stars, rain, clouds, and string lights. |
| `SLEEP` | Curled-up sleeping blob on the beanbag with slow breathing, closed eyes, blush pixels, and fading `Z_GLYPH` particles. |
| `HOT` | Wide red eyes (`#EF4444`) and animated blue sweat drop trickling down the side of the head. |
| `HAPPY` | Triggered for `1.6s` whenever you tap the room canvas: high bounce, fast tail wag, happy `^ ^` eyes, and floating pink `HEART_GLYPH`. |
| `NOTIF` | Alert posture facing the pulsing desk phone stand. |

---

## 4. The Pixel Room & Interactive Props

`Room.kt` bakes two static lighting passes (`bakedLit` with Bayer-quantized warm `lampIntensity` cone lighting, and `bakedNight` with cool balcony moonlight) and composites dynamic elements every frame:

- **Desk Workstation (`x = 18..118`)**:
  - **14" Laptop on Riser Stand (`x = 39..61`)**: Elevated display with quantized ambient screen glow cast onto the surrounding wall, mechanical keyboard with mint/slate keycaps, mouse, and pen.
  - **27" Widescreen External Mesh Monitor (`x = 74..101`)**: VESA-mounted `28x20` monitor (`26x16` OLED panel) wired to the laptop by a display cable, showing live `telegram-antigravity-connector` peer nodes.
  - **Overhanging Desk Bar Lamp (`x = 77..104`)**: Rises alongside the external monitor and overhangs its top bezel, casting warm dithered light across the full desk when `lampOn` is true (dims automatically when locked or `user_idle`).
  - **World-Map Desk Mat (`x = 26..94`)**: Anchors the keyboard, mouse, and external monitor stand.
  - **Steel Water Bottle (`x = 19..22`)**: Brushed metallic bottle on the left corner of the desk; sparkles with rising cyan bubbles during `water_reminder`.
  - **Phone Stand (`x = 24..30`) & Desk Toy (`x = 31..32`)**: Mini phone displays a tiny Thing wallpaper at rest, pulses indigo with vibration ticks on notifications, and shows a green charging LED (or blinking red low-battery LED) at its base.
  - **Ceramic Chai Mug (`x = 95, y = 54`)**: Sits between the monitor stand and lamp base until The Thing picks it up during idle chai breaks.
  - **Charger Brick (`x = 69..72`)**: Emits rising yellow lightning bolts (`BOLT_GLYPH`) and a blinking green LED during background charging animations.
  - **Closed Legion Laptop (`x = 106..117`)**: Rests on the right end of the desk; spins an animated cooling fan (`fx = 112, fy = 53`) with orange heat wisps during background CPU/update workloads.
  - **Dynamic Desk Paper Clutter**: Stacks paper sheets (`deskClutter = 1..3`) when Git working tree is dirty, RAM >= 75%, or Linux PSI memory/IO pressure rises.
- **Wall & Furniture**:
  - **Live Analog Wall Clock (`x = 54, y = 15`)**: Hour and minute hands track real local system time.
  - **Split AC Unit (`x = 98..125, y = 3..10`)**: Blinking green power LED and periodic dithered cool-air mist bursts every 9 seconds when the room is lit.
  - **Sunburst Acoustic Guitar (`x = 26..39`)**: Wall-mounted on the left with tuning pegs, frets, soundhole rosette, and hanging strap.
  - **Wall Mandala (`cx = 124, cy = 30`) & Floating Shelf (`x = 112..128`)**: Geometric wall mandala above a shelf holding a potted sunflower, red figurine, and mini picture frame.
  - **Living Room Art Foundation:** named material ramps (52 base colors), desaturated navy curtains, four polaroids, fluorescent wall tube, pegboard tools, under-desk PC/router/UPS/bin/plushie, and a stepped floor rug. A warm sunlight parallelogram fades in from 09:30, stays anchored to the curtain gap (`[gapX0, gapX1]`) with opaque curtains, sweeps leftward across the tiled floor from 10:00 to 14:00, and fades out over the final 20 minutes by 14:00 (dimmed by cloudy/foggy weather and blocked by rain, storm, or snow).
  - **Pixel HUD:** state pill, media controls, dismiss chip, debug text, and alert edge glow use snapped bitmap glyphs or dithered pixel bands. Touch controls remain at least 48 dp.
  - **Ergonomic Mesh Chair (`x = 122..137`) & Purple Beanbag (`x = 158..178`)**: Used for calls, chai breaks, and sleeping.
- **Balcony Window & Live Sky (`x = 178..200`)**:
  - Framed by pleated navy curtains with rod rings and warm twinkling fairy string lights.
  - Sky gradient adapts to `dawn`, `day`, `sunset`, `night`, or `cyber` themes with distant city building silhouettes and lit night windows.
  - Live Open-Meteo weather renders twinkling stars + occasional **shooting stars** (`clear` night), drifting clouds (`cloudy`), falling rain streaks (`rain`), or drifting snowflakes (`snow`), plus swaying balcony plant leaves.
- **Confetti Burst**: Full-room falling 4-color pixel confetti on `build.succeeded`, `test.passed`, `power.full`, and `agent.completed`.

---

## 5. Laptop & External Mesh Monitor Screen Modes

### Laptop Screen (`19x11`, `ScreenMode`)
- `OFF`: Powered-down dark glass with subtle diagonal reflection line.
- `IDLE`: Indigo-violet desktop wallpaper with terminal window and blinking cursor.
- `CODE`: Smoothly scrolling multi-color syntax lines (`codeScroll` speed proportional to live CPU %) + optional 3-bar music equalizer in bottom-right.
- `APPROVAL`: Scrolling code overlaid with a flashing amber confirmation modal (`!` icon + green/red action buttons) and bright amber wall glow.
- `WATER`: Animated pixel water glass filling with a sloshing cyan wave (`#38BDF8`) and aqua wall glow.
- `CALL`: Split-screen video call showing a human avatar on the left, The Thing on the right, and a blinking red recording dot.
- `MUSIC`: 9-band animated gradient audio visualizer (`accent -> #FF7AA2`).
- `HOT`: Flashing crimson thermal alert bar with yellow warning exclamation mark.
- `BG_CPU`: 9 live per-core load bars shifting from green (`#4ADE80`) to red (`#EF4444`) with workload intensity.
- `BG_DISK`: 32-block defrag/write matrix filling sequentially with a bright white write-head pixel.
- `BG_UPDATE`: Rotating 6-dot gear animation + amber installation progress bar.
- `BG_NET`: Animated directional arrow (cyan down-arrow for downloads, orange up-arrow for uploads) + transfer progress bar.

### External 27" Mesh Monitor (`26x16`, `drawNodeMonitor`)
- Powers down cleanly (`ScreenMode.OFF`) with a dim standby LED when the laptop sleeps.
- Renders a 2px status header bar with an overall cluster health LED (green = all online & synced, amber = out of sync, blinking red = node offline).
- Displays side-by-side **`10x9` Node Cards**:
  - Colored top status strip + glowing `2x2` active LED (`#22C55E` / `#86EFAC` pulse when online, blinking `#EF4444` when offline).
  - OS micro-glyph: `>_` terminal prompt for `linux`, cyan `2x2` window pane grid for `windows`.
  - Gold crown (`#FACC15`) on whichever node is currently `is_main` (Telegram Main active poller).
  - `8px` live CPU load bar and `6px` battery bar + `1px` sync indicator (`#4ADE80` synced / `#F59E0B` drifted).
- **Live Mesh Link Bridge**: 4px link between the cards with a green packet bouncing back and forth when both nodes are online (switches to a red `x` if a peer drops).
- **ECG Heartbeat Strip**: Scrolling 24px green heartbeat waveform along the bottom of the panel (flatlines in red on node outage).

---

## 6. Idle Behaviors & Long-Idle Background Activity Showcase

### Calm Idle Rotation (when you are active/present, `primary_state == "idle"`)
Cycles unhurriedly every **28 seconds** through up to 6 stations:
1. **Reading / Chilling** on the floor (`readX = 136`).
2. **Chai Break** in the office chair (`chairX = 130`) holding the steaming mug from the desk.
3. **Big Stretch** by the chair (`floorByChairX = 143`) with full inhale-hold-relax animation.
4. **Balcony Gazing** (`windowSpotX = 189`) watching the city lights and weather.
5. **Guitar Jamming** (`guitarSpotX = 34`) under the acoustic guitar.
6. **Mesh Check** (`meshSpotX = 71`, enabled when `telegram-antigravity-connector` is active): hops onto the desk and looks up at the 27" Mesh Monitor (`"Checking the mesh monitor (2/2 online)"`). Also triggers immediately during idle if any peer node goes offline (`"Mesh alert: windows offline"`).

### Background Activity Showcase (when `primary_state == "idle"` and GNOME `user_idle == True`, unlocked)
Tracked by `BackgroundActivityTracker` (`daemon/background.py`) with an **8-second hold window** to prevent bursty flicker and **20-second rotation** when multiple background tasks run simultaneously:

| Kind | Detection Threshold | Room & Character Choreography |
|---|---|---|
| `updating` | Top CPU process is `apt`, `apt-get`, `dpkg`, `packagekitd`, `unattended-upgr`, `snapd`, `fwupd`, or `flatpak` (>= 2% CPU) | Types at laptop (`BG_UPDATE` spinning gear + progress bar); cooling fan spins on the closed Legion. |
| `download` | Partial download (`.crdownload`, `.part`, `.download`) in `~/Downloads` or RX >= `400 KB/s` | Walks back and forth fetching taped cardboard boxes from the balcony and stacking them (`2..5` boxes) at `pileX = 96`; blue data packets stream in through the window; laptop shows `BG_NET` download screen. |
| `upload` | Network TX >= `250 KB/s` | Picks boxes off the desk-side stack and carries them out to the balcony; orange packets stream outward; laptop shows `BG_NET` upload screen. |
| `cpu` | System CPU >= `25%` (labels top non-kernel process if >= 5%) | Types at laptop (`BG_CPU` per-core bars); closed Legion fan spins proportional to load with orange heat wisps above 50% intensity. |
| `disk` | Combined disk read + write >= `4 MB/s` | Types at laptop (`BG_DISK` block matrix) while an amber drive-activity LED flickers on the laptop base. |
| `charging` | Battery state is `charging` | Stands by the charger brick on the desk as yellow `BOLT_GLYPH` sparks float upward and the green charger LED pulses. |

While active, an **IN THE BACKGROUND** HUD ticker lists up to 4 concurrent background jobs (`↓`, `↑`, `⚙`, `⟳`, `▤`, `⚡`). The instant you touch the laptop or any trigger fires, The Thing exits the showcase immediately.

---

## 7. Telegram-Antigravity-Connector Mesh Integration

`ConnectorWatcher` (`daemon/watchers/connector.py`) polls `http://127.0.0.1:8765/api/peer/nodes` every `10s` authenticating via `/home/surajwork/Coding/misc/telegram-antigravity-connector/.peer_secret` (`X-Peer-Token` header):
- Populates `payload["connector"]` with each node's `name`, `os`, `online`, `role`, `is_main`, `latency_ms`, `cpu_percent`, `battery`, and `in_sync` status.
- Renders both on the **27" pixel Mesh Monitor** in the room and in a compact **`MESH`** HUD pill above the vitals strip (`MESH  ● linux  ● windows★ 9ms`).
- Emits discrete `EventBus` reactions after baseline:
  - `node.online` -> plays 8-bit connect chirp.
  - `node.offline` -> plays 8-bit error buzz, shifts monitor glow red, and brings The Thing over to inspect the monitor when idle.
  - `node.failover` -> plays 8-bit notification chirp when `is_telegram_main` switches nodes.

---

## 8. Daily Hydration / Water Reminder System

`HydrationScheduler` (`daemon/watchers/hydration.py`) plans reminders across the waking day:
- **Default 8-slot schedule**: `09:30`, `11:00`, `12:30`, `14:30`, `16:00`, `17:30`, `19:30`, `21:30` (hot-reloadable via `config.yaml`).
- **Smart startup & hold behavior**:
  - On daemon boot, slots more than 15 minutes in the past are marked elapsed so restarting never blasts stale morning alerts.
  - If a slot comes due while the laptop is locked, suspending, or on a call (`mic_active`), it **holds quietly** and fires once you unlock or finish the call (coalescing multiple missed slots into one so they never stack back-to-back).
  - Auto-expires after `reminder_ttl_sec` (`90s` default) so an unattended unlocked desk never chimes indefinitely.
- **Phone UX**:
  - Wakes the screen, pulses all 4 screen borders in `#38BDF8` aqua-cyan, animates `Pose.WATER` + `ScreenMode.WATER` + sparkling steel bottle, and repeats the 8-bit water-droplet arpeggio every 5 seconds.
  - **1-tap resolution**: tap anywhere on the room canvas or tap `✕` on the speech bubble to send `{"cmd":"dismiss_water"}`, increment today's hydration counter, and play the 8-bit `playWaterGulp()` chime.

---

## 9. OLED Sleep Dimming, Trigger Wake & Screen Border Glows

- **Automatic Sleep & Disconnect Dimming (`MainActivity.kt`, `ThingScreen.kt`)**:
  - Whenever the laptop locks/suspends (`sleeping` / `screenLocked`), **or** when ADB disconnects (`connection != CONNECTED`), the phone lowers hardware window brightness to `0.01f` and fades in an `88%` black OLED scrim (`600ms` tween) while keeping `FLAG_KEEP_SCREEN_ON` active so Android's keyguard lockscreen never blocks instant wakeup.
  - **Instant Wake on Triggers**: Restores system brightness (`BRIGHTNESS_OVERRIDE_NONE`) and clears the scrim immediately when the laptop unlocks, ADB reconnects to an awake session, an urgent state fires (`on_call`, `approval_needed`, `water_reminder`, `teams_notif`), a discrete reaction/overlay arrives, the Customizer opens, or you tap the screen (grants a **6-second temporary peek wake**).
- **OLED Burn-In Pixel Shift**: Shifts the entire viewport in a 2px 4-corner cycle every 30 seconds (toggleable).
- **Pulsing Edge Border Glow (`ApprovalBorderGlow`)**: Renders a pulsing `34dp` 4-edge inward gradient + `3dp` crisp perimeter stroke (`850ms` reverse loop) in `#F59E0B` amber for `approval_needed` and `#38BDF8` aqua for `water_reminder`.

---

## 10. Classic 8-Bit Chiptune Sound Synthesizer

`RetroSfx.kt` synthesizes `22050 Hz` 16-bit mono PCM waveforms (`SQUARE`, `PULSE25`, `TRIANGLE`, and pitched `NOISE`) in memory with attack/release envelopes (zero audio assets, zero external libraries) routed through `AudioAttributes.USAGE_NOTIFICATION` so system notification volume and Do Not Disturb are respected:

| Sound Method | Trigger | Waveform & Character |
|---|---|---|
| `playApproval()` | `approval_needed` (repeats every 5s until resolved) | Urgent 2-note square-wave prompt chime (`A5 -> D6`). |
| `playWaterReminder()` | `water_reminder` (repeats every 5s until dismissed) | 3-droplet rising triangle/pulse pitch-sweep arpeggio. |
| `playWaterGulp()` | Tapping canvas or `✕` to dismiss water reminder | Happy 2-gulp triangle sweep + high pulse sparkle. |
| `playConfetti()` | Confetti / `build.succeeded`, `test.passed`, `power.full`, `agent.completed` | Classic 4-note square victory fanfare (`C5-E5-G5-C6`). |
| `playNotification()` | Distinct incoming desktop notification or `node.failover` | Friendly 2-note 25% pulse chirp (`E5 -> B5`). |
| `playError()` | `build.failed`, `test.failed`, `agent.failed`, `wifi.disconnected`, `adb.unauthorized`, `node.offline` | Descending retro square buzz (`E4 -> A3`). |
| `playItemPickup()` | `fs.download_complete`, `fs.new_music`, `fs.new_image`, `fs.file_created` | Quick 3-note pulse item-pickup arpeggio. |
| `playTapHappy()` | Tapping The Thing on screen | Quick coin/jump upward pitch sweep. |
| `playCall()` | Entering `on_call` | Soft double triangle phone-ring chirp. |
| `playOverheated()` | Entering `overheated` | Pitched noise hiss + descending warning tone. |
| `playSleep()` / `playWake()` | Entering or waking from `sleeping` | Gentle falling triangle lullaby / soft rising wake chirp. |
| `playConnect()` / `playDisconnect()` | WebSocket / USB / `adb.connected` / `node.online` transitions | Retro power-up chirp / falling disconnect tone. |

---

## 11. Customization, Palettes, Accessories & Themes

Tap the top-right gear icon on the phone to open `CustomizerSheet` (renders as a right-hand glass drawer in landscape so the room stays visible, or a bottom sheet in portrait). All settings persist locally in `SharedPreferences`:

- **Character Palettes (`PixelPalettes`)**:
  - `cyber_mint` (Cyber Mint, `#4BE8B0` body / `#38BDF8` accent)
  - `mochi_cream` (Mochi Cream, `#FFF3E0` body / `#FFAB40` accent)
  - `retro_amber` (Retro Amber, `#FFB74D` body / `#80CBC4` accent)
  - `lavender` (Lavender Ghost, `#C5A3FF` body / `#64FFDA` accent)
  - `midnight` (Midnight Cat, `#4A5568` body / `#F6E05E` eyes / `#63B3ED` accent)
- **Custom Accessories**: `none`, `sprout` (green leaf sprout), `beanie` (red knit beanie with white pom), `glasses` (pixel frames), `crown` (gold royal crown with ruby pixel).
- **Room Themes**: `auto` (tracks real local clock across `dawn`, `day`, `sunset`, `night`), `night`, `sunset`, `cyber`.
- **Preview State Simulator**: Live one-tap preview chips for `Live`, `Idle`, `Working`, `Approval!`, `Water`, `Media`, `On Call`, `Teams`, `Sleep`, and `Hot`.
- **Toggles**:
  - `Keep Screen On (Desk Dock)`
  - `OLED Burn-In Pixel Shift`
  - `Show Laptop Vitals` (toggles bottom CPU/RAM/BAT/Weather strip + `MESH` node strip)
  - `Sound Alerts` (toggles all 8-bit `RetroSfx` chimes)

---

## 12. Linux Daemon Watchers & Telemetry Architecture

- **`system_telemetry.py`**: Zero-subprocess tiered reads from `/proc/stat`, `/proc/meminfo`, `/proc/vmstat`, `/proc/diskstats`, `/proc/net/dev`, `/proc/pressure/{cpu,io,memory}` (Linux PSI), and `/sys/class/{hwmon,thermal}` (1s CPU/RAM/net, 2s PSI/disk/swap, 3s thermals/fans).
- **`power.py`**: UPower D-Bus + `sysfs` battery polling and `systemd-logind` `PrepareForSleep` / `PrepareForShutdown` signals (propagates `system_suspending` immediately before suspend).
- **`connectivity.py`**: NetworkManager D-Bus signals (Wi-Fi, SSID, Ethernet, VPN, captive portal) + async TCP ping latency probe.
- **`hardware.py`**: `udevadm monitor` for instant USB hotplug (triggers immediate ADB sync) and DRM external monitor detection + BlueZ D-Bus for Bluetooth devices/audio.
- **`audio.py` & `media.py`**: Event-driven `pactl subscribe` for PipeWire mic active, mic mute, raw audio playback, and output sink type + cached MPRIS D-Bus player metadata and transport controls (`play_pause`, `next`, `previous`).
- **`notifications.py`**: Native D-Bus `BecomeMonitor` on `org.freedesktop.Notifications` with priority app filtering, Teams keyword matching, and TTL bubble expiry.
- **`gnome.py`**: Connects to `org.thething.GnomeBridge` (Wayland extension) for window category (`ide`, `terminal`, `browser`, `comms`, `media`, `other`), workspace changes, fullscreen, lock, and idle state (never transmits private window titles), with native `org.gnome.ScreenSaver` and `org.gnome.Mutter.IdleMonitor` D-Bus listeners always active.
- **`antigravity.py`**: `mtime` + `size` cached inspection of `~/.gemini/antigravity-cli` and `~/.gemini/antigravity` transcripts to detect active agent sessions, current tool phase, and stalled approval prompts.
- **`dev_hooks.py`**: Listens on `$XDG_RUNTIME_DIR/the-thing-hooks.sock` (`0600`) for shell/build/test events and reconciles watched Git repositories (branch, dirty count, conflicts, ahead/behind).
- **`filesystem.py`**: Watches `~/Downloads` (excluding noisy build/cache dirs) to track in-progress partial downloads and emit `fs.download_complete`, `fs.new_music`, `fs.new_image`, and `fs.file_created`.
- **`connector.py`**: Polls local `telegram-antigravity-connector` `/api/peer/nodes` for Tailscale/LAN peer mesh health.
- **`hydration.py`**: Manages daily scheduled water breaks with lock/call hold and auto-TTL expiry.
- **`weather.py`**: 30-minute cached `ipwho.is` + `open-meteo.com` condition, temperature, sunrise/sunset, wind speed/direction, and WMO weather code lookup. New weather values are additive and nullable in schema 2.0.

---

## 13. ADB Bridge & Auto-Recovery

`AdbBridge` (`daemon/adb_bridge.py`) manages zero-config USB tethering:
- Verifies actual ground-truth `adb -s <serial> reverse --list` rules on every sync instead of trusting an in-memory serial cache. If laptop suspend/resume or a USB power reset drops `tcp:27190` while the phone remains listed in `adb devices`, the daemon silently restores `adb reverse tcp:27190 tcp:27190` without spamming `am start`.
- Auto-launches `com.thething.app/.MainActivity` only when a device is newly attached.
- Reconciles every `3s` while no phone client is connected on the WebSocket (and every `12s` while connected, plus instantaneously on `udev` USB events).

---

## 14. WebSocket Protocol & Commands

The daemon listens on `ws://127.0.0.1:27190` and sends `"type": "state"` (`"schema": "2.0"`) packets whenever the state fingerprint changes or every `15s` heartbeat.

Supported client-to-daemon JSON commands:
- `{"cmd": "ping"}` -> replies `{"type": "pong"}`
- `{"cmd": "media", "action": "play_pause" | "next" | "previous"}` -> controls active MPRIS player
- `{"cmd": "dismiss_notif"}` -> clears active notification bubble
- `{"cmd": "dismiss_water"}` -> marks current water reminder completed and clears it
- `{"cmd": "trigger_water"}` -> triggers an immediate live water reminder (useful for testing)
- `{"cmd": "simulate", "state": "<primary_state>", "ttl_sec": 8.0}` -> temporarily overrides `primary_state`
- `{"cmd": "simulate_event", "event": "build.succeeded", "data": {}}` -> emits a synthetic `EventBus` reaction
- `{"cmd": "diagnostics"}` -> returns host capability probe results, collector latencies/health, and the 15 most recent `EventBus` events

---

## 15. Configuration Reference (`config.yaml`)

`config.yaml` in the repo root is hot-reloaded automatically on save:

```yaml
life:
  enabled: true
  session_idle_reset_min: 2.0
  activity_days: 35
```

`life.enabled` is reserved for the Android Living Room behavior director (P3). P0 establishes deterministic Android scene primitives and fixes the LED marquee state priority and sleeping moonlight pass. During sleep, the room uses its night palette and the wall marquee shows dim `ZZZ`; urgent states take precedence over ambient ticker text. No daemon payload or schema change is required for these P0 fixes.

```yaml
server:
  host: "127.0.0.1"
  port: 27190
  adb_auto_reverse: true
  adb_auto_launch: true
  poll_interval_sec: 1.0
  heartbeat_sec: 15.0

character:
  name: "The Thing"
  palette: "cyber_mint"   # cyber_mint | mochi_cream | retro_amber | lavender | midnight
  accessory: "none"       # none | beanie | glasses | sprout | crown

antigravity:
  enabled: true
  watch_dirs: ["~/.gemini/antigravity-cli", "~/.gemini/antigravity"]
  active_window_sec: 8.0
  approval_stall_sec: 6.0

notifications:
  enabled: true
  priority_apps: ["teams", "microsoft teams", "slack", "google chrome", "thunderbird"]
  teams_keywords: ["teams", "mentioned you", "sent a message", "meeting", "call"]
  bubble_ttl_sec: 10.0
  include_body: true

media:
  enabled: true
  detect_raw_audio: true

system:
  enabled: true
  detect_screen_lock: true
  high_cpu_threshold: 80.0
  high_temp_threshold: 80.0
  psi_interval_sec: 2.0
  thermal_interval_sec: 3.0
  battery_interval_sec: 15.0

connectivity:
  enabled: true
  expose_ssid: true
  ping_host: "1.1.1.1"
  ping_port: 443
  ping_interval_sec: 15.0

gnome:
  enabled: true
  idle_timeout_ms: 120000

developer:
  enabled: true
  watched_repos: ["/home/surajwork/Coding/misc/the-thing"]
  git_reconcile_sec: 15.0

filesystem:
  enabled: true
  watch_dirs: ["~/Downloads"]
  poll_sec: 2.5

hydration:
  enabled: true
  reminder_ttl_sec: 90.0
  schedule: ["09:30", "11:00", "12:30", "14:30", "16:00", "17:30", "19:30", "21:30"]

connector:
  enabled: true
  url: "http://127.0.0.1:8765/api/peer/nodes"
  secret_path: "/home/surajwork/Coding/misc/telegram-antigravity-connector/.peer_secret"
  poll_sec: 10.0
```

---

## 16. Quick Start, Hooks & Testing

### 1. Manage the Linux Daemon (`systemd --user`)
```bash
systemctl --user status the-thing.service
systemctl --user restart the-thing.service
journalctl --user -u the-thing.service -f
```

Query live collector health and recent events:
```bash
cd /home/surajwork/Coding/misc/the-thing
.venv/bin/python -m daemon.main --diagnostics
```

### 2. Optional Shell & Build/Test Hooks
Add to `~/.zshrc` (or `~/.bashrc`):
```bash
source /home/surajwork/Coding/misc/the-thing/scripts/shell_hook.zsh
```
Wrap builds or test runs so The Thing puts on goggles, scrolls fast code, and bursts confetti on pass:
```bash
./scripts/tt-run build ./gradlew assembleDebug
./scripts/tt-run test pytest -q
```

### 3. Enable the GNOME Wayland Extension (Optional)
```bash
gnome-extensions enable the-thing-bridge@thething.local
```

### 4. Build & Install the Android App
```bash
cd /home/surajwork/Coding/misc/the-thing/android
./gradlew installDebug
```

### 5. Run Daemon Unit Tests
```bash
cd /home/surajwork/Coding/misc/the-thing
.venv/bin/python -m unittest discover -s tests -v
```

Additional deep-dive notes live in [docs/ARCHITECTURE_AUDIT.md](docs/ARCHITECTURE_AUDIT.md), [docs/TELEMETRY_ARCHITECTURE.md](docs/TELEMETRY_ARCHITECTURE.md), and [docs/PERFORMANCE_AND_LANGUAGE_EVALUATION.md](docs/PERFORMANCE_AND_LANGUAGE_EVALUATION.md).
