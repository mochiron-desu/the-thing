# The Thing

<p align="center">
  <img src="docs/readme-hero.png" alt="The Thing running on an Android phone: a cozy pixel-art desk at night with a tiny companion, live laptop and mesh activity, and a city window" width="100%">
</p>

<p align="center"><strong>A tiny desk companion for your Android phone and Linux laptop.</strong></p>

The Thing turns an old or spare Android phone into a living pixel-art desk display. A small character hangs out in a cozy room and reacts to what is happening on your laptop: work, music, calls, notifications, weather, hydration breaks, and background tasks.

It is made for people who like a little personality on their desk, especially if they already use Android and Ubuntu or another Linux desktop. Connect the phone over USB, set it beside your computer, and let the room do its thing.

## What you get

- **A room that feels alive.** The companion wanders, stretches, plays guitar, watches the weather, takes chai breaks, and curls up when your laptop locks.
- **At-a-glance laptop signals.** See when your system is busy, hot, charging, or working through a download or update.
- **Gentle reminders.** Hydration nudges appear at scheduled times and can be dismissed with a tap.
- **Music and notification reactions.** The character puts on headphones for music and perks up for selected desktop notifications.
- **A display you can make your own.** Choose a character palette, accessory, and room theme, then preview different moods from the phone.
- **Optional connected-device status.** If you use the companion connector, the room can show whether its peer devices are online.
- **Quiet sleep behavior.** When your laptop locks or the USB connection drops, the phone dims to save power. Alerts and a tap can wake the room.

The screen is designed as a small pixel-art scene, not a dashboard. Its character and room react while useful details stay available in compact status labels.

## See it in action

The image above is a real capture from the Android app. The displayed data, including activity labels and connected peers, reflects the machine and network active at the time of capture.

## What you need

- An Android phone, preferably one that can stay on your desk
- A Linux laptop or desktop; the daemon is built around Ubuntu and GNOME, with some integrations optional
- A USB cable and Android Debug Bridge (`adb`)
- Python 3.12 for the laptop daemon

The phone connects to the laptop through ADB. The Linux daemon gathers local signals and sends them to the app over a private WebSocket tunnel. You do not need a cloud account for the core room experience.

## Get started

From the project directory:

```bash
# Start the Linux daemon
./scripts/start.sh
```

In another terminal, connect your Android phone with USB debugging enabled and install the app:

```bash
cd android
adb devices
./gradlew installDebug --no-daemon
adb shell am start -n com.thething.app/.MainActivity
```

The daemon creates the ADB reverse connection automatically. For a hands-off setup, it can run as a user systemd service. See [the project setup notes](#running-it-as-a-service) below.

> This is a personal project and currently expects a Linux laptop plus a USB-connected Android phone. It is not a general-purpose Android widget or a plug-and-play app for every desktop OS.

## Make it yours

Open the gear button in the app to choose a character palette, add an accessory, change the room theme, or preview a state. The room can follow local time, or stay in a selected night, sunset, or cyber look.

You can also adjust reminder times and other daemon behavior in [`config.yaml`](config.yaml). Most configuration changes reload automatically; Python code changes require restarting the daemon.

## Running it as a service

The daemon can run in your user session with systemd:

```bash
systemctl --user status the-thing.service
systemctl --user restart the-thing.service
journalctl --user -u the-thing.service -n 50 --no-pager
```

The service unit is installed at `~/.config/systemd/user/the-thing.service` and starts `scripts/start.sh`.

## Optional integrations

The core setup works locally. Additional features are available if you use their related services:

- **GNOME bridge:** adds active-window category and screen-lock signals.
- **Telegram Antigravity Connector:** shows connected peer health on the room monitor.
- **Web alerts:** an optional Cloudflare relay and small web app can send an alert to the phone when you are away from your desk. This requires configuring the relay and its secrets; see [`cloudflare-relay/`](cloudflare-relay/).

These integrations are optional. Without them, the room still uses the signals available from the daemon and Android connection.

## How it works

The project has three main pieces:

1. A Python daemon on Linux reads system and desktop signals.
2. An Android app renders the pixel room and plays small synthesized chiptune sounds.
3. A GNOME Shell extension can provide extra desktop state when installed.

The daemon serves local state over WebSocket on `127.0.0.1:27190`. A separate local endpoint on `127.0.0.1:27191` is used by the optional web-alert integration. The app connects over ADB reverse, so the main app traffic stays on the local machine and USB link.

## Troubleshooting

- **The app says it cannot connect:** check `adb devices`, then restart the daemon and reopen the app. The phone must be authorized for USB debugging.
- **The room is dark:** this is expected while the laptop is locked or ADB is disconnected. Unlock the laptop or tap the phone screen for a brief wake.
- **Some signals are missing:** several signals depend on optional desktop integrations or GNOME. The rest of the room continues to work without them.

## For developers

The main folders are `daemon/` (Linux service), `android/` (Android app), `gnome-extension/` (optional GNOME integration), `cloudflare-relay/` (optional remote alert relay), and `docs/` (web trigger PWA).

Useful local checks:

```bash
.venv/bin/python -m unittest tests/test_daemon.py -v
cd android && ./gradlew testDebugUnitTest --no-daemon
```

For Android debug renderer controls and more daemon commands, see the development notes in [`AGENTS.md`](AGENTS.md).

## License

No license has been added yet. Ask before reusing or redistributing the code or artwork.
