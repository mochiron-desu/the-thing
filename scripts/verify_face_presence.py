#!/usr/bin/env python3
"""Self-check pipeline for The Thing's front-camera ML Kit face presence flow.

Checks:
1. ADB device connected.
2. CAMERA permission granted to com.thething.app.
3. Active camera owned by com.thething.app is Facing: Front (not Back).
4. Daemon WebSocket diagnostics reachable.
5. Live FacePresenceCamera inference logs arrive with zero Dynamite/ML Kit errors.
6. End-to-end daemon hit count increments when faces are detected on the phone
   (or via optional --probe-daemon synthetic command).
"""

from __future__ import annotations

import argparse
import asyncio
import json
import re
import subprocess
import sys
import time
from typing import Dict, List, Optional, Tuple

import websockets

APP_PKG = "com.thething.app"
DAEMON_WS = "ws://127.0.0.1:27190"


def run(cmd: List[str], timeout: float = 10.0) -> Tuple[int, str]:
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def check_adb_device() -> Tuple[bool, str]:
    rc, out = run(["adb", "devices"])
    if rc != 0:
        return False, f"adb failed: {out}"
    devices = [line.split("\t")[0] for line in out.splitlines()[1:] if line.strip().endswith("\tdevice")]
    if not devices:
        return False, "no authorized ADB device found"
    return True, f"device={devices[0]}"


def check_camera_permission() -> Tuple[bool, str]:
    rc, out = run(["adb", "shell", "dumpsys", "package", APP_PKG])
    if rc != 0:
        return False, "dumpsys package failed"
    for line in out.splitlines():
        if "android.permission.CAMERA:" in line:
            granted = "granted=true" in line
            return granted, line.strip()
    return False, "CAMERA permission entry not found"


def parse_active_camera_facing(dump: str) -> Tuple[Optional[str], Optional[str]]:
    """Return (camera_id, facing) for com.thething.app from dumpsys media.camera."""
    active_id: Optional[str] = None
    for line in dump.splitlines():
        if APP_PKG in line and "Camera ID:" in line:
            m = re.search(r"Camera ID:\s*(\d+)", line)
            if m:
                active_id = m.group(1)
                break
    if active_id is None:
        return None, None

    # Build camera_id -> facing map from the "Device <id> maps to" / "Camera <id>:" blocks.
    facing_by_id: Dict[str, str] = {}
    current_id: Optional[str] = None
    for line in dump.splitlines():
        m_dev = re.match(r"^\s*==\s*Camera device\s+(\d+)\s+dynamic info", line)
        m_static = re.match(r"^\s*==\s*Camera HAL device device@\S+/(\d+)", line)
        if m_dev:
            current_id = m_dev.group(1)
        elif m_static:
            current_id = m_static.group(1)
        elif current_id is not None and "Facing:" in line:
            m_face = re.search(r"Facing:\s*(\w+)", line)
            if m_face:
                facing_by_id[current_id] = m_face.group(1)
    # Fallback: Pixel/AOSP dumpsys lists static blocks in ID order (0, 1, ...)
    if active_id not in facing_by_id:
        facings = re.findall(r"Facing:\s*(\w+)", dump)
        idx = int(active_id)
        if 0 <= idx < len(facings):
            facing_by_id[active_id] = facings[idx]
    return active_id, facing_by_id.get(active_id)


def check_front_camera() -> Tuple[bool, str]:
    rc, out = run(["adb", "shell", "dumpsys", "media.camera"], timeout=15.0)
    if rc != 0:
        return False, "dumpsys media.camera failed"
    cam_id, facing = parse_active_camera_facing(out)
    if cam_id is None:
        return False, f"{APP_PKG} does not currently have a camera open (is app in foreground and laptop unlocked?)"
    if facing is None:
        return False, f"camera ID {cam_id} open, but could not determine facing"
    return facing.lower() == "front", f"camera_id={cam_id} facing={facing}"


async def get_diagnostics() -> dict:
    async with websockets.connect(DAEMON_WS, open_timeout=3) as ws:
        await ws.send(json.dumps({"cmd": "diagnostics"}))
        for _ in range(10):
            raw = await asyncio.wait_for(ws.recv(), timeout=3)
            msg = json.loads(raw)
            if msg.get("type") == "diagnostics":
                return msg
    raise RuntimeError("did not receive diagnostics response from daemon")


async def probe_daemon_face_presence() -> Tuple[bool, str]:
    before = (await get_diagnostics()).get("face_presence")
    if before is None:
        return False, "daemon diagnostics missing face_presence block (restart the-thing.service?)"
    async with websockets.connect(DAEMON_WS, open_timeout=3) as ws:
        await ws.send(json.dumps({"cmd": "face_presence", "present": True}))
        await asyncio.sleep(0.2)
    after = (await get_diagnostics()).get("face_presence") or {}
    if before.get("screen_locked"):
        ok = not after.get("active") and after.get("hits") == before.get("hits")
        return ok, f"screen_locked=True ignored={ok} hits={after.get('hits')}"
    ok = bool(after.get("active")) and int(after.get("hits", 0)) > int(before.get("hits", 0))
    return ok, f"active={after.get('active')} lease={after.get('lease_remaining_sec')}s hits={before.get('hits')}->{after.get('hits')}"


def sample_logcat(seconds: float) -> Tuple[List[Tuple[int, int, str]], List[str]]:
    """Clear logcat, wait `seconds`, return ([(faces, ms, line)], errors)."""
    run(["adb", "logcat", "-c"])
    time.sleep(seconds)
    _, out = run(["adb", "logcat", "-d", "-s", "FacePresenceCamera:V", "DynamiteModule:W", "DynamiteModule:E", "AndroidRuntime:E"])
    samples: List[Tuple[int, int, str]] = []
    errors: List[str] = []
    for line in out.splitlines():
        m = re.search(r"faces=(\d+)\s+ms=(\d+)", line)
        if m:
            samples.append((int(m.group(1)), int(m.group(2)), line.strip()))
        elif "On-device face detection failed" in line or "Front camera bind failed" in line:
            errors.append(line.strip())
        elif "Invalid GmsCore" in line or "com.google.mlkit.dynamite.face not found" in line or "FATAL EXCEPTION" in line:
            errors.append(line.strip())
    return samples, errors


def record(results: List[Tuple[str, bool, str]], name: str, ok: bool, detail: str) -> None:
    tag = "PASS" if ok else "FAIL"
    print(f"[{tag}] {name}: {detail}")
    results.append((name, ok, detail))


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify The Thing front-camera face presence pipeline.")
    parser.add_argument("--seconds", type=float, default=6.0, help="Logcat sampling window in seconds (default: 6)")
    parser.add_argument("--probe-daemon", action="store_true", help="Send a synthetic face_presence hit to verify daemon lease logic")
    parser.add_argument("--require-face", action="store_true", help="Fail if no face was detected during the sample window")
    args = parser.parse_args()

    results: List[Tuple[str, bool, str]] = []

    ok, detail = check_adb_device()
    record(results, "adb_device", ok, detail)
    if not ok:
        return 1

    ok, detail = check_camera_permission()
    record(results, "camera_permission", ok, detail)

    ok, detail = check_front_camera()
    record(results, "front_camera_active", ok, detail)

    try:
        diag_before = asyncio.run(get_diagnostics())
        fp_before = diag_before.get("face_presence")
        if fp_before is None:
            record(results, "daemon_diagnostics", False, "missing face_presence block (restart the-thing.service)")
        else:
            record(results, "daemon_diagnostics", True, f"screen_locked={fp_before['screen_locked']} active={fp_before['active']} hits={fp_before['hits']}")
    except Exception as exc:
        fp_before = None
        record(results, "daemon_diagnostics", False, str(exc))

    samples, errors = sample_logcat(args.seconds)
    if errors:
        record(results, "mlkit_errors", False, f"{len(errors)} error(s), first: {errors[0]}")
    else:
        record(results, "mlkit_errors", True, "0 errors")

    if samples:
        total_faces = sum(f for f, _, _ in samples)
        max_faces = max(f for f, _, _ in samples)
        avg_ms = sum(ms for _, ms, _ in samples) / len(samples)
        record(
            results,
            "live_inference",
            True,
            f"frames={len(samples)} avg_ms={avg_ms:.1f} total_faces={total_faces} max_faces={max_faces}",
        )
    else:
        total_faces = 0
        record(results, "live_inference", False, f"no FacePresenceCamera frame logs in {args.seconds:.1f}s")

    if fp_before is not None:
        try:
            fp_after = asyncio.run(get_diagnostics()).get("face_presence") or {}
            delta = int(fp_after.get("hits", 0)) - int(fp_before.get("hits", 0))
            if total_faces > 0:
                record(
                    results,
                    "e2e_face_hit",
                    delta > 0,
                    f"phone_faces={total_faces} daemon_hit_delta={delta} active={fp_after.get('active')}",
                )
            elif args.require_face:
                record(results, "e2e_face_hit", False, "no face seen in sample window (--require-face)")
            else:
                print(f"[SKIP] e2e_face_hit: no face in front of camera during {args.seconds:.1f}s window (daemon_hit_delta={delta})")
        except Exception as exc:
            record(results, "e2e_face_hit", False, str(exc))

    if args.probe_daemon:
        try:
            ok, detail = asyncio.run(probe_daemon_face_presence())
            record(results, "daemon_lease_probe", ok, detail)
        except Exception as exc:
            record(results, "daemon_lease_probe", False, str(exc))

    failed = [name for name, ok, _ in results if not ok]
    print(f"\nSummary: {len(results) - len(failed)}/{len(results)} passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
