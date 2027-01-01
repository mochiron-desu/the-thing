# AGENTS.md — The Thing

> **Maintenance Rule:** Any AI agent modifying architecture, build/deploy steps, config keys, systemd services, Cloudflare Worker routes/secrets structure, alert behavior, or tests **must update this file in the same session** to keep it accurate. Never write real secrets, passcodes, or tokens into this file.

## What It Is Made Of

`the-thing` is a laptop-to-phone pixel desk companion with five components:

1. **Python Daemon (`daemon/`)**
   - Polls system telemetry, Antigravity/Codex/FreeBuff agent status, GNOME lock/idle/window state, media, notifications, hydration schedule, away recap, weather, connector mesh health, and background activity.
   - Serves live state over WebSocket on `127.0.0.1:27190` (`daemon/main.py`), including the additive `senses` block (weather wind/WMO/sunrise/sunset, `session_minutes`, `build_fail_streak`, `commits_today`, `activity_35d`, `agent_phase`).
   - Polls Antigravity AI quota every `quota.interval_sec` (default 120 s, `quota.enabled`) by running `agy usage --json` (`daemon/watchers/quota.py`) and exposes the additive `quota` block (`available`, `source`, `groups[].limits[]` with `percent_left`/`resets_at`, `lowest`, and `history`). Weekly snapshots are saved every `quota.snapshot_interval_sec` (default 300 s) to `quota.history_path` (default `~/.local/state/the-thing/quota-history.json`, `quota.history_days` default 8, downsampled to 240 points) for the phone's depletion graph and burn estimate.
  - Watches MPRIS media over D-Bus (`daemon/watchers/media.py`) with raw `Get`/`GetAll` property calls instead of introspection proxies, because some players (Chromium) answer `Introspect` with an empty `<node />`. Falls back to raw PipeWire audio detection when `media.detect_raw_audio` is enabled.
   - Automatically runs `adb reverse tcp:27190 tcp:27190` and launches the Android app when a device connects (`daemon/adb_bridge.py`). Optional USB trust (`server.adb_require_trust`, default on): serials live in `~/.config/the-thing/trusted_usb.json`; the first run adopts already-plugged phones, new phones wait as `adb.pending_trust` until trusted (manage with `scripts/adb_trust.py list|trust <serial>|ignore <serial>`).
   - Exposes a hardened local HTTP endpoint on `127.0.0.1:27191` (`POST /api/v1/alert`, `POST /api/v1/notify`, `GET /health`) for remote LED alerts and short watch-style notifications (`daemon/watchers/web_trigger.py`). `notify` accepts `{title, text, app, seconds, wake}` and queues a transient `toast` in the state payload.
   - Approval prompts (`daemon/watchers/approvals.py`, `approvals` config): a loopback hook server on `127.0.0.1:27192` accepts Codex/Claude `PermissionRequest` and Antigravity `PreToolUse` payloads. The Antigravity hook matches only `ask_question|ask_permission` (when the agent asks the user something); normal tool calls and file edits follow Antigravity's own permission rules and never trigger a phone card. Unanswered Antigravity hooks answer `{"decision":"allow"}` so they delegate to Antigravity's normal checks instead of blocking (Antigravity is fail-closed)., shows the request as `approvals.active` in the state payload, and returns the phone's decision (`approval_decision` WebSocket command). Fails open (no decision) when no phone is connected, disabled, cap reached, or timeout. Hooks are installed only by the user with `python scripts/install_approval_hooks.py install [--source codex|claude|antigravity|all]` (status/remove supported; backups `.thething.bak`).
   - Optional Wi-Fi/TLS link (`daemon/watchers/wifi_link.py`, `wifi_link` config): generates a self-signed cert under `~/.config/the-thing/tls/`, serves WSS on `0.0.0.0:27193`, and pairs with a one-time 5-minute code. The phone connects with a pinned certificate fingerprint; links carry `thething://pair?v=1&pc=...&fp=...&port=...&h=...&c=...`. Mint a link with `python scripts/pair_wifi.py` (WebSocket `pairing_code`, loopback only). Tokens are stored hashed in `~/.config/the-thing/wifi-link.json`. Port `27193` also serves single-use ticket-authenticated live camera streaming on `/stream?ticket=...` (`daemon/stream_gateway.py`, forwarding RAM-only binary frames plus `face_directory` / `face_action` messages) and HMAC-signed mesh device face directory subscriptions on `/faces` (`auth_device`, `get_faces`, `face_action`).
   - Config-driven rules (`daemon/rules.py`, `rules` list in `config.yaml`): `when` conditions (`primary_state`, `base`, `agent_state`, `agent_source`, `agent_phase`, `screen_locked`, `mic_active`, `media_playing`, `water_active`, `build_status`, `test_status`, `cpu_percent_above`, `cpu_temp_above`, `battery_below`) and `then` actions (`notify`, `buzz`, `reaction`, `led`). Supports `for_sec`, `hold_sec` (default 4 s), `cooldown_sec`, `during` (`HH:MM-HH:MM`), `priority`, and `led` text override while active. Active ids are in `rules.active`.
   - Privacy: while the laptop is locked (`screen_locked`/suspending), `notification` and `toast` are redacted to a generic “New notification” (with `locked: true`) and `notification_history` is empty.
   - Connects outbound over WSS to the Cloudflare relay (`daemon/watchers/relay_client.py`), reading `RELAY_URL` and `RELAY_TOKEN` from `~/.config/the-thing/relay.env` (or environment variables).
2. **Android Companion App (`android/`)**
   - Kotlin + Jetpack Compose app (`com.thething.app`, entry `MainActivity.kt`, main UI `ThingScreen.kt`).
   - Renders a `216x100` pixel room and character via `PixelBuffer` / `Room` / `SceneBrain`, with deterministic `WorldClock` / seeded `Rng` primitives and a headless `Room.render(...)` entry point for simulation tests.
   - Room daylight includes a warm ray-cast floor patch that fades in from 09:30, stays anchored to the curtain gap (`[gapX0, gapX1]`) with opaque curtains, sweeps leftward across the tiled floor from 10:00 to 14:00, and fades out over the final 20 minutes by 14:00; cloudy/foggy weather reduces it and rain/storm/snow blocks it. When the laptop is locked (`sleeping`) or ADB is disconnected (and no urgent alert/tap-wake is active), the phone drops to hardware minimum brightness (`0.01f`), pauses room frame rendering at 0 FPS, and shows a centered full-screen 8-bit `HH:MM` Always-On Display with 8-bit essentials (day/date, weather, phone + laptop battery, hydration count, active track/background task) on true black (`#000000`) with a 4-phase rotating sub-pixel dot-matrix mask (0% consecutive-minute OLED pixel overlap); tapping anywhere wakes the sleeping room (closed curtains, off lamp/screens) for 6 seconds.
   - Plays 8-bit sounds via `RetroSfx.kt` (including an optional looping ambient bed: rain, night crickets, or a day pad, chosen from weather and local time), connects to the daemon WebSocket over ADB reverse (`ThingSocketClient.kt`), and has a debug-only broadcast receiver (`ui/DebugReceiver.kt`) for time, weather, freeze, overlay, and screenshot controls. The Laptop vitals inspector shows `senses` focus minutes, commits today, build fail streak, the 35-day activity strip, and mic mute state; `agent.completed` reaction speech uses `reaction.data.agent` when present. The disconnected label keeps the last connected time ("last seen Nm ago").
   - Away guard (phone-side): while the laptop is locked, presence is `away`, or the link is disconnected, `FacePresenceCamera` keeps the front camera analyzing at `960x720` (`minFaceSize = 0.05f`, `750 ms` armed interval, also during the AOD clock) when `awayGuardEnabled` is on. A luma-grid motion detector with a noise-adaptive threshold and auto-exposure shift removal ignores near-black frames (`mean luma < 5`) and lowers its threshold in dim frames; it gates ML Kit object detection (`com.google.mlkit:object-detection`, `SINGLE_IMAGE_MODE`, with large moving foreground fallback during motion) plus multi-face identity recognition across up to 4 faces per frame. CameraX 1.5.3; hardware low-light boost is requested at bind time when `CameraInfo.isLowLightBoostSupported` is true (Android 15+ devices that support it). `Owner` and `Trusted` profiles suppress intruder alerts; `Watch` profiles alert immediately (`⚠️ Watchlist face`), `Known` profiles send a labeled notice once per track (`👤 Known face`), clear non-owner faces (`sim < 0.35`) alert on frame 1, and borderline unknown faces/persons use a 2-frame / 2.0 s grace window (3 frames during single-person recent-owner continuity) before sending an annotated JPEG snapshot directly from the phone to Telegram (`net/TelegramNotifier.kt`, `sendPhoto`, up to 3 retry attempts). Color-coded, left-to-right numbered (`#1`, `#2`, ...) face bounding boxes and name/category/similarity pills (`ui/FaceOverlay.kt`: green `Owner`/`Trusted`, blue `Known`, red `Watch`, amber `Unknown`, orange body-only `Person`) are drawn across Away Guard alert photos, `/photo` snapshots (which run on-demand face recognition and attach interactive classification sessions), `CameraStreamFrames` live video stream frames (~9 FPS emit with ~3 Hz overlay refresh plus normalized `faces` box metadata in each frame JSON header), and the phone's `Manage face recognition` live `PreviewView` (`FILL_CENTER` + front-camera X-mirror). The bot token and chat ID are entered in Customize, encrypted with an Android Keystore AES-GCM key, and stored only in `noBackupFilesDir`; they are never logged or committed. The token must not be placed in source, config, or AGENTS.md. While the app UI is running (`MainActivity` starts/stops it), `TelegramNotifier.startCommandPolling` long-polls Telegram `getUpdates` on The Thing's own dedicated camera bot token (separate from the connector's `@aiendpointbot`) and accepts `/photo`, `/status`, `/state`, `/faces`, `/face`, `/name`, `/classify`, `/merge`, `/forget`, `/help`, and alert feedback only from the saved chat ID. Multi-face photos (`2+` detected people) open an interactive **Face Selector Hub** (`tfs2|<sid>|<idx>|<act>|<pid>` callbacks `<= 64` bytes) matching the `#1`, `#2` boxes on the image, with per-face classification sub-menus, in-place `✅` caption updates, optional `[🔍 Zoom Face Crops]` close-up cards, and numbered text replies (`"#2 trusted Siya"`, `"#1 me"`, `"#2 ignore"`), while single-face photos present 1-tap classification buttons directly. `/faces` provides interactive inline sorting (`Category`, `Recent`, `Frequent`, `A-Z`) and category filtering (`All`, `Trusted`, `Known`, `Watch`), while `/face <id|name>` opens a profile card (with local `96x96` thumbnail if available) to reclassify, rename, trim variants, merge, or delete. Message offsets are stored in SharedPreferences (`telegram_poll`, cleared when the config changes); pending messages from before the first poll are skipped so old commands do not fire.
   - Recognized Presence & Multi-Person Face Registry (`ui/FacePresenceCamera.kt` / `ui/FaceIdentityRecognizer.kt`): uses ML Kit landmarks (`LEFT_EYE`, `RIGHT_EYE`, `NOSE_BASE`, `MOUTH_LEFT`, `MOUTH_RIGHT`, `MOUTH_BOTTOM`) with geometric right-side-up ordering and closed-form 2D Umeyama similarity alignment onto Intel `face-reidentification-retail-0095`'s `96x112 -> 128x128` template, linear RGB exposure lift on severely dim crops (`meanLuma < 68`), and 2-frame track embedding smoothing (`MATCH_THRESHOLD = 0.45f`, single-hit high-confidence `0.55f`). Profiles (`owner`, `trusted`, `known`, `watch`, max 12 deduplicated variants at `< 0.94` cosine similarity, optional `96x96` JPEG thumbnail) live in `noBackupFilesDir/face_profiles_v2.json` with zero per-frame disk I/O (legacy unaligned `desk_face_template.bin` is archived once to `desk_face_template.bin.v1.bak`). Face setup on the phone provides a two-column landscape live preview supporting both owner and named `Trusted`/`Known`/`Watch` enrollment. Only `owner` hits send `face_presence` to the daemon; the daemon classifies `present`, `away` (camera active without a match for 90s), `unknown` (camera unavailable or heartbeat stale after 35s), and `paused`, persisting only state transitions and timestamps in `~/.local/state/the-thing/recognized-presence.jsonl` (90-day retention).
   - Interactive props: `MESH_MONITOR`, `LAPTOP`, `NOTIFICATIONS`, `HYDRATION`, `LED_BOARD` (tapping `LED_BOARD` during an alert sends `{"cmd":"dismiss_led_alert"}`), `GUITAR`, `CHAI`.
   - Approval card (`ui/WatchNotificationCard.kt`): shows `approvals.active` with Allow/Deny; high-risk tools need a second tap within 3 s. Sends `{"cmd":"approval_decision","id":...,"decision":"allow"|"deny"|"always"}`.
   - Watch-style notification card: shows `toast` or `notification` as a centered card; tap expands, auto-closes after 6 s (20 s while expanded); locked cards hide private text.
  - Desk dashboard (`ui/DashboardScreen.kt`, pure helpers in `ui/DashboardModel.kt`): swipe left on the room to open a full-screen Desk page; swipe right to return. The swipe follows the finger (`dashProgress` 0..1, subtle room parallax) and snaps open/closed on release using drag distance and velocity. Landscape layout is three equal full-height columns with 12 dp gaps: header (Desk, weather, clock); left Antigravity quota card with a model recommendation (or "All models used up") and per-model limits; middle Needs attention (sync problems + exhausted quotas + recent alerts, title count equals item count, hidden when empty), AI agent and Laptop; right Media, Water ("Next reminder tomorrow" after the goal), You. Tapping the quota card opens the weekly depletion graph with linear burn estimates from the snapshot history. Uses one sans-serif font with `tnum` figures, muted card titles, blue bars with amber/red thresholds from `DashThresholds` in `DashboardModel.kt` (disk used 85%, quota left 25%, battery 20%, RAM 80%, CPU 80%). Media titles strip leading "- " and "(N)" counts; durations and MB use `formatDuration`/`formatMb`. "Sync now" only renders if a sync action exists (none in the daemon yet). It closes when the laptop sleeps/locks and keeps the screen awake while open. Debug-only `dashboard_test` modes (`exhausted`, `offline`, `zero`, `longtitle`, `history`, `missing`, `live`) render synthetic states for screenshot checks.
   - Custom character animation packs (`engine/CharacterPack.kt`): place frames in `Android/data/com.thething.app/files/character_packs/<name>/` as `<anim>_<n>.png` (only `idle` required; `pet.json` optional with `fps`, `anchor`, `anims`, `transitions`). State-to-animation fallbacks live in `resolveCharacterAnimation`. Pick Built-in / Auto (daemon `character.pack`) / a pack in Customize.
   - Connection section in Customize: paste a `thething://pair...` link to pair over pinned TLS Wi-Fi; USB/ADB reverse is still tried first when plugged in. `ThingSocketClient` manages USB + paired Wi-Fi fallback.
   - Direct Phone-to-LapDeck Peer Server (`net/DirectPeerServer.kt`): `com.thething.app` embeds a lightweight RFC 6455 TLS WebSocket server listening on `0.0.0.0:27193` directly on the watcher phone (Pixel 7a), serving `/stream` (RAM-only binary camera frames + numbered face boxes + live categorization), `/faces` (recent face sightings, timings, thumbnails, and saved face management), and `/health`. When connected to the paired laptop daemon, `daemon/main.py` syncs the pinned TLS certificate/key and `lap-deck` HMAC verifier (`direct_peer_sync`) into Android Keystore AES-GCM encrypted storage (`noBackupFilesDir/direct_peer_secret.bin`, with on-device Android Keystore RSA-2048 self-signed fallback when standalone). Clients authenticate with a replay-protected HMAC-SHA256 `auth_device` handshake (`device_id`, `ts`, `nonce`, `sig`), preserving single-viewer locking, phone-side `streamConsentMode` (`always` / `ask` / `never`), on-screen `● LIVE` banner + local Stop, `WifiLock`/`WakeLock` low-latency streaming, and 180 s max duration with zero dependency on the laptop or connector being online.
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
    approvals.py                    # AI approval store, hook HTTP server, hook installers
    wifi_link.py                    # TLS cert, pairing codes, tokens, pairing link parser
    quota.py                        # Antigravity AI quota via `agy usage --json`
  rules.py                          # Config-driven when -> then rules engine
scripts/install_approval_hooks.py   # Install/remove/status Codex/Claude/Antigravity hooks
scripts/pair_wifi.py                # Mint a one-time Wi-Fi pairing link from the daemon
scripts/adb_trust.py                # List/trust/ignore USB phones
android/                            # Gradle + Kotlin Compose Android project
  app/build.gradle.kts              # Android dependencies, including CameraX camera-view for face setup preview
  app/src/main/java/com/thething/app/engine/WorldClock.kt # Injectable clock and deterministic RNG
  app/src/main/java/com/thething/app/engine/RoomPalette.kt # Named material ramps and hue-shifted shade helper
  app/src/main/java/com/thething/app/engine/StateGrade.kt  # Whole-room dithered state grades, vignette, optional film grain
  app/src/main/java/com/thething/app/engine/PixelFont.kt   # Shared 3x5 marquee/HUD bitmap glyphs
  app/src/main/java/com/thething/app/engine/CharacterPack.kt # User PNG frame packs, state fallback mapping, transition player
  app/src/main/java/com/thething/app/world/ActorManager.kt # Deterministic ambient actors (bird, moth, plane, lamp flicker)
  app/src/main/java/com/thething/app/ui/PixelHud.kt        # Pixel-snapped Compose panels and text
  app/src/main/java/com/thething/app/ui/WatchNotificationCard.kt # Watch card + approval card UI
  app/src/main/java/com/thething/app/ui/PersonTracker.kt # Per-person track matching across camera frames
  app/src/main/java/com/thething/app/net/TelegramNotifier.kt # Keystore-encrypted Telegram token store + sendPhoto alerts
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

### Approvals, Wi-Fi Pairing & USB Trust

```bash
# Install AI approval hooks (run once; restart agent sessions afterward)
.venv/bin/python scripts/install_approval_hooks.py install
.venv/bin/python scripts/install_approval_hooks.py status

# Mint a one-time Wi-Fi pairing link for the phone (paste in Customize -> Connection)
.venv/bin/python scripts/pair_wifi.py

# Trust or ignore a new USB phone (new phones hold until trusted)
.venv/bin/python scripts/adb_trust.py list
.venv/bin/python scripts/adb_trust.py trust <serial>
```

Relevant `config.yaml` keys: `approvals.{enabled,host,port,timeout_sec,max_pending}`, `wifi_link.{enabled,host,port,code_ttl_sec,state_path,tls_dir}`, `quota.{enabled,interval_sec,snapshot_interval_sec,history_path,history_days,binary}`, `rules` (list), `character.pack`, `server.adb_require_trust`, `server.adb_auto_trust_initial`, `server.adb_trust_path`. Restart the service after Python changes.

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
- `{"cmd": "approval_decision", "id": "<id>", "decision": "allow"|"deny"|"always"}`
- `{"cmd": "pairing_code"}` (loopback only; returns a one-time Wi-Fi pairing link)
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
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd send_photo
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd clear_time
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd clear_weather
adb shell am broadcast -n com.thething.app/.ui.DebugReceiver -a com.thething.DEBUG --es cmd dashboard_test --es mode exhausted
```

`dashboard_test` modes: `exhausted`, `offline`, `zero`, `longtitle`, `history`, `missing`, `live`. `history` adds synthetic quota snapshots for the depletion graph. `send_photo` forces the front camera on (even when the away guard is disarmed, tracking is paused, or the preview is open) and captures the current JPEG frame; it skips the motion/person checks and cooldown, and logs under `FacePresenceCamera`. The app runs a Telegram `getUpdates` loop on The-Thing's own camera bot (`TelegramNotifier.startCommandPolling`, started by `MainActivity`): it handles `/photo` (direct photo reply via `PhotoRequests`), `/status`/`/state`, and alert feedback ("That's me" / "False alert" buttons and text replies) directly on the phone. `/photo` sent to the connector bot (`@aiendpointbot`) still arrives through the daemon `phone_command` field, which queues a `PhotoRequests` request with `request_id`/`incident_id`. Captured frames are sent as WebSocket `guard_snapshot` messages and forwarded by `daemon/security_bridge.py` to the connector; guard events (`unknown_person`, `owner_recognized`, `camera_unavailable`, `camera_recovery`, `away_armed`, `away_disarmed`) use `guard_event` and are forwarded as device-signed events. Both triggers use the shared `PhotoRequests` state in `TelegramNotifier.kt`; a plain watcher thread (not a Compose coroutine) mirrors pending requests into camera state, and a 2 s watchdog in `FacePresenceCamera` rebinds the camera after a bind failure, camera loss, or an analyzer that delivers no frames for 6 s, so manual photos work without an app restart.

## Security Mesh Bridge (Cross-Device)

- `daemon/security_bridge.py` adds a signed loopback HTTP server on `127.0.0.1:27194` for connector requests (`/api/v1/connector/snapshot`, `/api/v1/connector/away`, `/api/v1/connector/recognition-feedback`, `/health`). Incoming requests use per-device HMAC headers (`X-Device-Id`, `X-Device-Timestamp`, `X-Device-Signature`); stale, unknown-device, bad-signature and replayed requests are rejected.
- Phone WebSocket commands: `guard_event` (presence/away/camera events), `guard_snapshot` (`request_id`, `jpeg_b64`, `caption`), `phone_command_ack` (`id`, `ok`, `detail`). The daemon payload includes `phone_command` (at-most-one queued command for the phone) and `unified_away` (authoritative Away Mode snapshot plus applied version).
- Outbound events and snapshots are POSTed to the connector `/api/events/ingest` and `/api/events/guard-snapshot` with device signatures. Failed deliveries go to `~/.local/state/the-thing/security_outbox.jsonl` and retry with bounded exponential backoff (max 300 s).
- Config block `security_bridge` (`config.py`): `enabled`, `host` (`127.0.0.1`), `port` (`27194`), `connector_url`, `devices_path`, `connector_secret_path`, `device_id` (`the-thing`), `outbox_path`, `ack_timeout_sec`, `poll_sec`.
- Phone-side recognition feedback: `recognition_feedback` commands (`approve`, `trusted`, `known`, `watch`, `assign`, `remove`, or `dismiss`; aliases `false_alert` and `not_me` map to `dismiss`, `owner`/`me` map to `approve`, with `feedback_id`, `frame_id`, optional `track_id`/`incident_id`/`name`/`profile_id`) are applied by `FaceIdentityRecognizer.applyFeedback()`. Quality-gated aligned samples are deduplicated (`sim < 0.94`) and saved into `face_profiles_v2.json` without automatic silent enrollment. The same feedback and full `/faces` management are available directly from The Thing's own Telegram bot on the phone.
- Person tracking (`android/.../ui/PersonTracker.kt`): `PersonTracker` maintains separate `faceBox` and `bodyBox` coordinates per `PersonTrack` (matching body detections via tracking ID, body IoU, or upper-body face containment so torso boxes never clobber face-box continuity, and preserving tracks across arm/disarm transitions without resetting every frame). `unknown_person` is emitted once per track after the recognition grace window, `owner_recognized` once per track, and `presence_lost` after 10 s without sightings. `PendingFaceVariants` keeps the highest-quality aligned sample per track (45 min, up to 80 frames) for feedback.

The renderer writes `the-thing-debug.png` into app-private files when a screenshot is requested. `clear_time` and `clear_weather` return to live inputs. These commands do not change the daemon WebSocket schema.
