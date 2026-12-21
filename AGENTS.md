# AGENTS.md — The Thing

> **Maintenance Rule:** Any AI agent modifying architecture, build/deploy steps, config keys, systemd services, Cloudflare Worker routes/secrets structure, alert behavior, or tests **must update this file in the same session** to keep it accurate. Never write real secrets, passcodes, or tokens into this file.

## What It Is Made Of

`the-thing` is a laptop-to-phone pixel desk companion with five components:

1. **Python Daemon (`daemon/`)**
   - Polls system telemetry, Antigravity/Codex/FreeBuff agent status, GNOME lock/idle/window state, media, notifications, hydration schedule, away recap, weather, connector mesh health, and background activity.
   - Serves live state over WebSocket on `127.0.0.1:27190` (`daemon/main.py`), including the additive `senses` block (weather wind/WMO/sunrise/sunset, `session_minutes`, `build_fail_streak`, `commits_today`, `activity_35d`, `agent_phase`).
   - Automatically runs `adb reverse tcp:27190 tcp:27190` and launches the Android app when a device connects (`daemon/adb_bridge.py`).
   - Exposes a hardened local HTTP endpoint on `127.0.0.1:27191` (`POST /api/v1/alert`, `GET /health`) for remote LED alerts (`daemon/watchers/web_trigger.py`).
   - Connects outbound over WSS to the Cloudflare relay (`daemon/watchers/relay_client.py`), reading `RELAY_URL` and `RELAY_TOKEN` from `~/.config/the-thing/relay.env` (or environment variables).
2. **Android Companion App (`android/`)**
   - Kotlin + Jetpack Compose app (`com.thething.app`, entry `MainActivity.kt`, main UI `ThingScreen.kt`).
   - Renders a `216x100` pixel room and character via `PixelBuffer` / `Room` / `SceneBrain`, with deterministic `WorldClock` / seeded `Rng` primitives and a headless `Room.render(...)` entry point for simulation tests.
   - Room daylight includes a warm ray-cast floor patch that fades in from 09:30, stays anchored to the curtain gap (`[gapX0, gapX1]`) with opaque curtains, sweeps leftward across the tiled floor from 10:00 to 14:00, and fades out over the final 20 minutes by 14:00; cloudy/foggy weather reduces it and rain/storm/snow blocks it. When the laptop is locked (`sleeping`) or ADB is disconnected (and no urgent alert/tap-wake is active), the phone drops to hardware minimum brightness (`0.01f`), pauses room frame rendering at 0 FPS, and shows a centered full-screen 8-bit `HH:MM` Always-On Display with 8-bit essentials (day/date, weather, phone + laptop battery, hydration count, active track/background task) on true black (`#000000`) with a 4-phase rotating sub-pixel dot-matrix mask (0% consecutive-minute OLED pixel overlap); tapping anywhere wakes the sleeping room (closed curtains, off lamp/screens) for 6 seconds.
   - Plays 8-bit sounds via `RetroSfx.kt`, connects to the daemon WebSocket over ADB reverse (`ThingSocketClient.kt`), and has a debug-only broadcast receiver (`ui/DebugReceiver.kt`) for time, weather, freeze, overlay, and screenshot controls.
   - Recognized Presence uses ML Kit detection plus an on-device face embedding model in `ui/FacePresenceCamera.kt` / `ui/FaceIdentityRecognizer.kt`. It sends recognition hits and camera-active heartbeats over the existing WebSocket. Tracking can be explicitly paused from Customize, which also offers a local history-clear action. Camera frames and face embeddings stay on the phone. Face setup provides a two-column landscape live preview and temporary sample review; sample images are discarded when setup closes, and confirmed embedding templates are stored locally (multiple variants can be appended for glasses/lighting/angles, matching on max cosine similarity). The daemon classifies `present`, `away` (camera active without a match for 90s), `unknown` (camera unavailable or heartbeat stale after 35s), and `paused`. The daemon persists only state transitions and timestamps in `~/.local/state/the-thing/recognized-presence.jsonl`, retaining 90 days by default; it exposes today's approximate recognized stretches and observed gaps in the phone's Customize panel. Brief recognition gaps are merged into one reported session according to `presence.session_gap_sec`; tracked away state still follows `presence.away_after_sec`. Tune these settings and `presence.state_path` in `config.yaml`.
   - Interactive props: `MESH_MONITOR`, `LAPTOP`, `NOTIFICATIONS`, `HYDRATION`, `LED_BOARD` (tapping `LED_BOARD` during an alert sends `{"cmd":"dismiss_led_alert"}`), `GUITAR`, `CHAI`.
3. **Cloudflare Worker Relay (`cloudflare-relay/`)**
   - Worker name: `web-trigger-relay` (`https://web-trigger-relay.the-thing-site.workers.dev`).
   - Uses SQLite-backed Durable Object `AlertRelay` (`wrangler.jsonc`, `src/index.js`) for rate limiting (1 req / 60s / IP), 30-minute server-enforced session tokens (`sessions` table, SHA-256 hashed), alert persistence, and WebSocket hibernation/replay to the daemon.
   - Routes: `GET /health`, `POST /api/v1/verify` (validates `X-Thing-Passcode` and mints a strict 30-minute `X-Thing-Session` token), `POST /api/v1/logout` (revokes `X-Thing-Session` immediately), `POST /api/v1/alert` (requires valid `X-Thing-Session`), `GET /api/v1/status` (requires valid `X-Thing-Session`: returns daemon presence and activity only to aliases `S` and `MASTER`, and last alert `ackedAt`/`dismissedAt` for the signed-in alias), `GET /connect` (daemon WSS upgrade, bearer `RELAY_TOKEN`; also accepts `dismiss` and `status` messages from the daemon).
   - CORS locked to `ALLOWED_ORIGIN`: `https://mochiron-desu.github.io`.
4. **Static Web Trigger PWA (`docs/`)**
   - Installable GitHub Pages PWA (`https://mochiron-desu.github.io/the-thing/`, titled **The Thing**, backed by `docs/index.html`, `docs/manifest.webmanifest`, `docs/sw.js`, and `docs/icon-{192,512}.png`) serving a passcode-gated alert button (`POST /api/v1/verify`, `POST /api/v1/logout`, `POST /api/v1/alert`, `GET /api/v1/status`) with server-enforced 30-minute session tokens (`X-Thing-Session`, never storing raw passcodes) and an in-app install prompt when not running in standalone mode / not yet installed. Alias `S` receives a gentle pink theme and a **Nudge** label while sending the unchanged `ALERT!` payload. Desk presence and coarse activity are visible only to `S` and `MASTER`.
5. **GNOME Shell Extension (`gnome-extension/`)**
   - Exposes `org.thething.GnomeBridge` over D-Bus for active window category, workspace, and screen lock detection.

## Directory Map

```text
config.yaml                         # Hot-reloaded daemon configuration
daemon/
  main.py                           # WebSocket server, watcher loop, command router
  state_engine.py                   # LayeredStateResolver (schema 2.0 payload)
  events.py                         # EventBus + CapabilityRegistry
  adb_bridge.py                     # ADB reverse tunnel + auto-launch
  watchers/
    web_trigger.py                  # Local HTTP alert server + LED board state
    relay_client.py                 # Outbound WSS client to Cloudflare relay
    hydration.py                    # Scheduled water reminders
    gnome.py, antigravity.py, ...   # Telemetry & event watchers
    agents.py                       # Codex rollout + FreeBuff device-ops/SQLite trackers + merge_agent_statuses
android/                            # Gradle + Kotlin Compose Android project
  app/build.gradle.kts              # Android dependencies, including CameraX camera-view for face setup preview
  app/src/main/java/com/thething/app/engine/WorldClock.kt # Injectable clock and deterministic RNG
  app/src/main/java/com/thething/app/engine/RoomPalette.kt # Named material ramps and hue-shifted shade helper
  app/src/main/java/com/thething/app/engine/StateGrade.kt  # Whole-room dithered state grades, vignette, optional film grain
  app/src/main/java/com/thething/app/engine/PixelFont.kt   # Shared 3x5 marquee/HUD bitmap glyphs
  app/src/main/java/com/thething/app/world/ActorManager.kt # Deterministic ambient actors (bird, moth, plane, lamp flicker)
  app/src/main/java/com/thething/app/ui/PixelHud.kt        # Pixel-snapped Compose panels and text
cloudflare-relay/
  wrangler.jsonc                    # Worker + Durable Object config
  src/index.js                      # Worker fetch handler + AlertRelay DO
  .dev.vars.example                 # Placeholder secrets format (no real values)
docs/
  index.html                        # GitHub Pages trigger UI ("The Thing") + PWA install prompt + 30m auto-logout
  manifest.webmanifest              # Standalone PWA manifest ("The Thing")
  sw.js                             # Network-first app-shell service worker (bump CACHE version on shell edits)
  icon-192.png, icon-512.png        # Raster PNG app icons (any + maskable + apple-touch-icon)
scripts/start.sh                    # Creates .venv if missing, execs daemon.main
tests/test_daemon.py                # Python unittest suite
```

## Running & Managing the Daemon

The daemon runs as a user systemd service (`~/.config/systemd/user/the-thing.service`, `ExecStart=scripts/start.sh`, `Restart=always`):

```bash
systemctl --user status the-thing.service
systemctl --user restart the-thing.service
journalctl --user -u the-thing.service -n 50 --no-pager
```

Manual run (if not using systemd):

```bash
cd /home/surajwork/Coding/misc/the-thing
./scripts/start.sh
```

`config.yaml` is hot-reloaded for many settings, but **restart `the-thing.service` after editing Python code or watcher defaults** (such as `web_trigger.default_ttl_sec`).

### Local Relay Credentials

`daemon/watchers/relay_client.py` reads:
- `~/.config/the-thing/relay.env` (`RELAY_URL=wss://...`, `RELAY_TOKEN=...`, `chmod 600`)

## Testing

```bash
# Daemon unit tests
cd /home/surajwork/Coding/misc/the-thing
.venv/bin/python -m unittest tests/test_daemon.py -v

# Android unit tests + Kotlin compile check
cd /home/surajwork/Coding/misc/the-thing/android
./gradlew testDebugUnitTest --no-daemon
```

## Compiling & Deploying the Android App

```bash
cd /home/surajwork/Coding/misc/the-thing/android
adb devices
./gradlew installDebug --no-daemon
adb shell am start -n com.thething.app/.MainActivity
```

## Cloudflare Worker & Secrets

```bash
cd /home/surajwork/Coding/misc/the-thing/cloudflare-relay
npx wrangler secret list     # Lists secret names only (values are write-only)
npx wrangler deploy          # Deploys web-trigger-relay
```

### Secret Names & Format

Secrets are stored in Cloudflare as encrypted write-only values (see `cloudflare-relay/.dev.vars.example`):
- `PASSCODES_JSON`: JSON map of `{"<code>": "<alias>"}` checked with constant-time comparison in `src/index.js`. **Updating replaces the entire map**, so always include every existing passcode.
- `RELAY_TOKEN`: 64-char hex bearer token matching `~/.config/the-thing/relay.env` for `/connect`.

```bash
printf '{"1234":"ALIAS_ONE","5678":"MASTER"}' | npx wrangler secret put PASSCODES_JSON
```

Verify passcodes and server-enforced 30-minute sessions live:

```bash
# 1. Exchange passcode for a 30-minute session token (returns {ok, alias, token, expiresAt, ttlMs})
curl -s -w "\nHTTP %{http_code}\n" -X POST \
  https://web-trigger-relay.the-thing-site.workers.dev/api/v1/verify \
  -H "X-Thing-Passcode: <code>"

# 2. Poll status or send alert using X-Thing-Session (raw X-Thing-Passcode is rejected with 401)
curl -s -w "\nHTTP %{http_code}\n" \
  https://web-trigger-relay.the-thing-site.workers.dev/api/v1/status \
  -H "X-Thing-Session: <token>"

# 3. Revoke session immediately on lock/logout
curl -s -w "\nHTTP %{http_code}\n" -X POST \
  https://web-trigger-relay.the-thing-site.workers.dev/api/v1/logout \
  -H "X-Thing-Session: <token>"
```

### Web Trigger Auth & PWA Notes

- **Server-enforced 30m TTL (`cloudflare-relay/src/index.js`):** `SESSION_TTL_MS` is a strict, non-sliding `30 * 60 * 1000` ms from `/api/v1/verify`. `AlertRelay` SQLite `sessions` stores only `SHA-256(token)`, `SHA-256(passcode)`, `alias`, and `expires_at`. Removing or rotating a code in `PASSCODES_JSON` invalidates its active sessions immediately, and expired tokens return `401 session_expired` before per-IP alert rate limiting runs.
- **No client passcode storage (`docs/index.html`):** The browser clears legacy `the_thing_passcode`, stores only `the_thing_session` + `the_thing_session_expires_at`, enforces local auto-lock on timer + `visibilitychange`/`focus`/`pageshow`, and calls `POST /api/v1/logout` on lock.
- **PWA installability & cache (`docs/`):** App title/short name is **The Thing**. `docs/index.html` shows an install banner (`beforeinstallprompt` button on Chromium, Share -> Add to Home Screen instructions on iOS) whenever not running standalone and not yet installed (dismissing snoozes via `sessionStorage` for that tab session only). Bump `CACHE` in `docs/sw.js` when changing `docs/` app-shell assets, and deploy `cloudflare-relay` (`npx wrangler deploy`) alongside any auth route changes.

## Alert Behavior (Remote Web / LED Board)

- **Persistence (`web_trigger.py` & `config.yaml`):** `web_trigger.default_ttl_sec` is `0.0`, which means remote alerts persist indefinitely until dismissed (`{"cmd":"dismiss_led_alert"}` by tapping `LED_BOARD`). `docs/index.html` must **not** send a hardcoded `ttl_sec` or it overrides persistence.
- **Unlocked + connected (`ThingScreen.kt`):** Keeps the screen awake/lit and repeats `RetroSfx.playBuzzer()` every `5s` (matching `water_reminder`) until dismissed.
- **Laptop locked or ADB/socket disconnected:** Plays `RetroSfx.playBuzzer()` **once** for a new `alert_id`, wakes the screen briefly (`2.5s`), then dims back without repeating. If already active when locking/disconnecting, repeating stops and it dims back. Because the daemon persists the alert even while `screen_locked=True`, unlocking resumes persistent alerting.
- **Mic active (`on_call`):** Daemon sets `led_board.buzzer = false` while keeping the visual alert active.

## Agent Status Tracking (Antigravity, Codex, FreeBuff)

- **Antigravity (`daemon/watchers/antigravity.py`):** Reads `presence/*.lock` + `transcript.jsonl` tails from `antigravity.watch_dirs`.
- **Codex (`daemon/watchers/agents.py: inspect_codex`):** Tail-reads the newest `rollout-*.jsonl` under `agents.codex.sessions_dir` (`~/.codex/sessions`, directory scan cached ~2s, tail parse cached by `(mtime, size)`). Maps `task_started`/`reasoning` to `thinking`, `exec`/`apply_patch` tool calls to `executing`/`coding`/`testing` (held ~4.5s after tool output), `request_user_input_async` to `approval_needed`, and `task_complete`/`turn_aborted`/`final_answer` to `idle`.
- **FreeBuff (`daemon/watchers/agents.py: inspect_freebuff`):** Combines read-only SQLite `projects/*/desktop-v2.db` `threads` rows (`status='open'`: `turn_state='running'` → working, `attention_reason` → approval) with `state.json.device-operations/` (`.started` without matching `.json` = running command; newest op mtime = activity; phase from newest `.json` command). Caches listings/parses by mtime/size.
- **Merge (`merge_agent_statuses`):** Priority `approval_needed` > `working` (latest `last_activity_ts` wins ties) > `idle`; `active_sessions` is summed; the winning status supplies `source`, `current_tool`, `detail`, and `phase`. The merged status is still emitted in the backward-compatible `antigravity` payload block, which now also has a `source` field (`antigravity` | `codex` | `freebuff`).
- **Config (`config.yaml`):** `agents.codex` and `agents.freebuff` each have `enabled`, a data path (`sessions_dir` / `desktop_dir`), `active_window_sec`, and `approval_stall_sec`.
- **Events:** Working→idle transitions emit `agent.completed` with `source` (`codex` / `freebuff`) and data `{session, agent}`; recap labels use the agent name.
- **Relay desk status:** `daemon/main.py` sends a coarse presence and non-sensitive activity category to the relay. The Worker returns presence and activity only for authenticated aliases `S` and `MASTER`; it does not forward raw active-window titles or agent detail strings.
- **Face recognition and away recap:** An accepted face recognition hit updates recognized presence and dismisses the active away recap so its “Welcome back” message closes on recognition.

## Useful Daemon Commands (WebSocket `ws://127.0.0.1:27190`)

- `{"cmd": "ping"}`
- `{"cmd": "dismiss_led_alert"}` / `{"cmd": "dismiss_water"}` / `{"cmd": "dismiss_notif"}` / `{"cmd": "dismiss_recap"}`
- `{"cmd": "simulate", "state": "water_reminder", "ttl_sec": 6.0}` (pass `null` to clear)
- `{"cmd": "simulate_event", "event": "build.succeeded"}`
- `{"cmd": "diagnostics"}`

## Android Debug Renderer Controls (debug build only)

Always pass `-n com.thething.app/.ui.DebugReceiver` (Android 8+ drops implicit broadcasts to manifest receivers):

```bash
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd set_time --es time 12:00
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd set_weather --es weather clear
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd set_agent_phase --es phase editing
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd clear_agent_phase
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd spawn_actor --es actor bird
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd overlay --ez enabled true
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd freeze --ez enabled true
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd screenshot
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd clear_time
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd clear_weather
```

The renderer writes `the-thing-debug.png` into app-private files when a screenshot is requested. `clear_time` and `clear_weather` return to live inputs. These commands do not change the daemon WebSocket schema.
