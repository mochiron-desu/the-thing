"""Authenticated bridge between the phone/daemon and the connector incident engine.

Responsibilities:
- Accept signed connector control requests on loopback (snapshot request, away
  state, recognition feedback) and queue commands for the phone.
- Forward phone guard events and snapshots to the connector with device HMAC
  identity, persisting failed deliveries in a local outbox for bounded-backoff
  retry so temporary network drops never silently lose security events.
- Sync unified Away Mode desired state from the connector and report phone
  acknowledgements back to the authoritative connector state owner.
"""

from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import logging
import threading
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path
from typing import Any, Deque, Dict, List, Optional, Tuple
from collections import deque

log = logging.getLogger("the_thing.security_bridge")

MAX_SIGNATURE_AGE_SEC = 300.0
MAX_CLOCK_SKEW_SEC = 60.0
EVENT_TYPE_MAP = {
    "owner_recognized": "presence.owner_recognized",
    "unknown_person": "presence.unknown_person",
    "uncertain_person": "presence.uncertain_person",
    "presence_lost": "presence.lost",
    "camera_unavailable": "presence.camera_unavailable",
    "camera_recovery": "presence.camera_recovery",
    "away_armed": "presence.away_armed",
    "away_disarmed": "presence.away_disarmed",
}
EVENT_SEVERITY = {
    "presence.owner_recognized": "info",
    "presence.unknown_person": "high",
    "presence.uncertain_person": "medium",
    "presence.lost": "low",
    "presence.camera_unavailable": "medium",
    "presence.camera_recovery": "info",
    "presence.away_armed": "low",
    "presence.away_disarmed": "low",
}


def _body_digest(body: bytes) -> str:
    return hashlib.sha256(body or b"").hexdigest()


def sign_request(device_id: str, secret: str, timestamp: float, body: bytes) -> str:
    message = f"{device_id}\n{int(timestamp)}\n{_body_digest(body)}".encode("utf-8")
    return hmac.new(secret.encode("utf-8"), message, hashlib.sha256).hexdigest()


class SecurityBridge:
    def __init__(
        self,
        *,
        host: str = "127.0.0.1",
        port: int = 27194,
        connector_url: str = "http://127.0.0.1:8765",
        devices_path: Path | str = "/home/surajwork/Coding/misc/telegram-antigravity-connector/.mesh_devices.json",
        device_id: str = "the-thing",
        outbox_path: Path | str = "~/.local/state/the-thing/security_outbox.jsonl",
        ack_timeout_sec: float = 2.5,
        poll_sec: float = 5.0,
        connector_secret_path: Optional[Path | str] = None,
        on_away_change=None,
    ) -> None:
        self.host = host
        self.port = int(port)
        self.connector_url = connector_url.rstrip("/")
        self.devices_path = Path(devices_path).expanduser()
        self.device_id = device_id
        self.outbox_path = Path(outbox_path).expanduser()
        self.ack_timeout_sec = float(ack_timeout_sec)
        self.poll_sec = max(1.0, float(poll_sec))
        self.connector_secret_path = Path(connector_secret_path).expanduser() if connector_secret_path else None
        self.on_away_change = on_away_change

        self._lock = threading.RLock()
        self._commands: List[Dict[str, Any]] = []
        self._waiters: Dict[str, Dict[str, Any]] = {}
        self._seen_signatures: Dict[str, float] = {}
        self._outbox: List[Dict[str, Any]] = []
        self._connector_away: Dict[str, Any] = {"armed": False, "version": 0, "status": "unknown", "desired_armed": False, "fully_synchronized": False}
        self._machine_context: Dict[str, Any] = {}
        self._applied_away_version = 0
        self._applied_away_armed: Optional[bool] = None
        self._queued_away_key: Optional[Tuple[int, bool]] = None
        self._server: Optional[asyncio.AbstractServer] = None
        self._worker: Optional[threading.Thread] = None
        self._stop = threading.Event()
        self._load_outbox()

    # ----------------------------------------------------------- credentials

    def _load_devices(self) -> Dict[str, str]:
        try:
            if self.devices_path.is_file():
                data = json.loads(self.devices_path.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    return {str(k): str(v) for k, v in data.items() if k and v}
        except Exception as exc:
            log.warning("Could not read mesh device registry: %s", exc)
        return {}

    def _device_secret(self) -> str:
        devices = self._load_devices()
        if self.device_id in devices:
            return devices[self.device_id]
        if self.connector_secret_path and self.connector_secret_path.is_file():
            return self.connector_secret_path.read_text(encoding="utf-8").strip()
        return ""

    def _sign_headers(self, body: bytes) -> Dict[str, str]:
        ts = time.time()
        secret = self._device_secret()
        headers = {
            "X-Device-Id": self.device_id,
            "X-Device-Timestamp": str(int(ts)),
        }
        if secret:
            headers["X-Device-Signature"] = sign_request(self.device_id, secret, ts, body)
        return headers

    def verify_incoming(self, headers: Dict[str, str], body: bytes) -> Tuple[bool, str, Dict[str, str]]:
        lowered = {k.lower(): v for k, v in (headers or {}).items()}
        device_id = lowered.get("x-device-id", "").strip()
        ts_raw = lowered.get("x-device-timestamp", "")
        signature = lowered.get("x-device-signature", "").strip()
        if not device_id or not signature:
            return False, "missing device identity or signature", {}
        devices = self._load_devices()
        secret = devices.get(device_id)
        if not secret:
            return False, f"unknown device identity: {device_id}", {}
        try:
            ts = float(ts_raw)
        except (TypeError, ValueError):
            return False, "invalid device timestamp", {}
        now = time.time()
        if ts > now + MAX_CLOCK_SKEW_SEC:
            return False, "device timestamp is in the future", {}
        if now - ts > MAX_SIGNATURE_AGE_SEC:
            return False, "stale device timestamp", {}
        expected = sign_request(device_id, secret, ts, body)
        if not hmac.compare_digest(expected, signature):
            return False, "invalid device signature", {}
        with self._lock:
            # Replay protection: a signature value can be used once.
            if signature in self._seen_signatures:
                return False, "replayed request signature", {}
            self._seen_signatures[signature] = now
            cutoff = now - MAX_SIGNATURE_AGE_SEC
            for sig in [s for s, seen in self._seen_signatures.items() if seen < cutoff]:
                self._seen_signatures.pop(sig, None)
        return True, "ok", {"device_id": device_id}

    # --------------------------------------------------------------- outbox

    def _load_outbox(self) -> None:
        if not self.outbox_path.is_file():
            return
        try:
            with self.outbox_path.open("r", encoding="utf-8") as stream:
                for line in stream:
                    try:
                        item = json.loads(line)
                    except Exception:
                        continue
                    if isinstance(item, dict):
                        item.setdefault("attempts", 0)
                        item.setdefault("next_attempt_at", 0.0)
                        self._outbox.append(item)
        except OSError:
            pass

    def _save_outbox(self) -> None:
        try:
            self.outbox_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.outbox_path.with_suffix(self.outbox_path.suffix + ".tmp")
            with tmp.open("w", encoding="utf-8") as stream:
                for item in self._outbox[-200:]:
                    stream.write(json.dumps(item, separators=(",", ":")) + "\n")
            tmp.replace(self.outbox_path)
            try:
                self.outbox_path.chmod(0o600)
            except OSError:
                pass
        except OSError as exc:
            log.warning("Could not write security outbox: %s", exc)

    def _queue_outbox(self, kind: str, path: str, payload: Dict[str, Any]) -> None:
        with self._lock:
            self._outbox.append(
                {
                    "kind": kind,
                    "path": path,
                    "payload": payload,
                    "attempts": 0,
                    "next_attempt_at": 0.0,
                    "created_at": time.time(),
                }
            )
            self._save_outbox()

    def _post_connector(self, path: str, payload: Dict[str, Any], timeout: float = 4.0) -> Dict[str, Any]:
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        headers = {"Content-Type": "application/json", **self._sign_headers(body)}
        req = urllib.request.Request(f"{self.connector_url}{path}", data=body, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                data = json.loads(resp.read().decode("utf-8", errors="replace"))
            return data if isinstance(data, dict) else {"ok": True}
        except urllib.error.HTTPError as exc:
            try:
                detail = json.loads(exc.read().decode("utf-8", errors="replace")).get("error", str(exc))
            except Exception:
                detail = str(exc)
            return {"ok": False, "error": detail, "status": exc.code}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

    def _send_with_outbox(self, kind: str, path: str, payload: Dict[str, Any]) -> Dict[str, Any]:
        res = self._post_connector(path, payload)
        # 401/403/404 are permanent for this payload; do not retry forever.
        if not res.get("ok") and res.get("status") not in (400, 401, 403, 404):
            self._queue_outbox(kind, path, payload)
        return res

    def flush_outbox(self) -> int:
        now = time.time()
        delivered = 0
        with self._lock:
            items = list(self._outbox)
        remaining: List[Dict[str, Any]] = []
        for item in items:
            if float(item.get("next_attempt_at") or 0.0) > now:
                remaining.append(item)
                continue
            res = self._post_connector(item["path"], item["payload"])
            if res.get("ok") or res.get("status") in (400, 403, 404):
                delivered += 1
                continue
            item["attempts"] = int(item.get("attempts") or 0) + 1
            # Bounded exponential backoff (max 300s), keeps critical events queued.
            backoff = min(300.0, float(2 ** min(item["attempts"], 9)))
            item["next_attempt_at"] = now + backoff
            remaining.append(item)
        with self._lock:
            self._outbox = remaining
            self._save_outbox()
        return delivered

    # ------------------------------------------------------ phone guard input

    def handle_guard_event(self, msg: Dict[str, Any]) -> Dict[str, Any]:
        raw_type = str(msg.get("event_type") or msg.get("type") or "").strip()
        event_type = EVENT_TYPE_MAP.get(raw_type, raw_type)
        if not event_type:
            return {"ok": False, "error": "missing event_type"}
        payload = msg.get("payload") if isinstance(msg.get("payload"), dict) else {}
        # Merge top-level observation fields the phone may send.
        for key in ("owner_recognized", "person_detected", "person_confidence", "frame_id", "track_id", "track_first_seen", "was_alerted", "jpeg_b64", "caption", "captured_at"):
            if key in msg and key not in payload:
                payload[key] = msg[key]
        event_id = str(msg.get("event_id") or f"thing-{uuid.uuid4().hex[:16]}")
        envelope = {
            "schema_version": 1,
            "event_id": event_id,
            "incident_id": msg.get("incident_id"),
            "event_type": event_type,
            "source_device": "the-thing",
            "timestamp": float(msg.get("timestamp") or time.time()),
            "severity": str(msg.get("severity") or EVENT_SEVERITY.get(event_type, "info")),
            "payload": payload,
            "correlation_id": msg.get("correlation_id"),
            "delivery_status": "pending",
            "acknowledgement": None,
        }
        res = self._send_with_outbox("event", "/api/events/ingest", envelope)
        return {"ok": bool(res.get("ok")), "event_id": event_id, "incident_id": res.get("incident_id"), "detail": res.get("error")}

    def handle_guard_snapshot(self, msg: Dict[str, Any]) -> Dict[str, Any]:
        jpeg_b64 = str(msg.get("jpeg_b64") or "")
        if not jpeg_b64:
            return {"ok": False, "error": "missing jpeg_b64"}
        payload = {
            "request_id": str(msg.get("request_id") or msg.get("event_id") or f"snap-{uuid.uuid4().hex[:12]}"),
            "incident_id": msg.get("incident_id"),
            "jpeg_b64": jpeg_b64,
            "caption": str(msg.get("caption") or ""),
            "captured_at": msg.get("captured_at"),
            "source_device": "the-thing",
        }
        res = self._send_with_outbox("snapshot", "/api/events/guard-snapshot", payload)
        return {"ok": bool(res.get("ok")), "detail": res.get("error")}

    # ---------------------------------------------------- connector control

    def queue_command(self, command: Dict[str, Any]) -> str:
        cmd = dict(command)
        cmd.setdefault("id", f"cmd-{uuid.uuid4().hex[:12]}")
        cmd.setdefault("created_at", time.time())
        with self._lock:
            if cmd.get("type") == "away_guard":
                key = (int(cmd.get("version") or 0), bool(cmd.get("armed")))
                for existing in self._commands:
                    if existing.get("type") == "away_guard" and (int(existing.get("version") or 0), bool(existing.get("armed"))) == key:
                        return existing["id"]
            self._commands.append(cmd)
        return cmd["id"]

    def next_command(self) -> Optional[Dict[str, Any]]:
        with self._lock:
            return dict(self._commands[0]) if self._commands else None

    def pending_command_count(self) -> int:
        with self._lock:
            return len(self._commands)

    def request_snapshot(self, incident_id: str, request_id: str) -> Dict[str, Any]:
        cmd_id = self.queue_command(
            {"type": "photo_request", "incident_id": incident_id, "request_id": request_id}
        )
        return {"ok": True, "command_id": cmd_id, "detail": "snapshot request queued for phone"}

    def set_away_desired(self, armed: bool, version: int, source: str = "connector") -> Dict[str, Any]:
        key = (int(version), bool(armed))
        with self._lock:
            if self._queued_away_key == key:
                return {"ok": True, "detail": "already queued", "version": version}
            self._queued_away_key = key
        cmd_id = self.queue_command({"type": "away_guard", "armed": bool(armed), "version": int(version), "source": source})
        if self.on_away_change:
            try:
                self.on_away_change(bool(armed), int(version))
            except Exception:
                pass
        return {"ok": True, "command_id": cmd_id, "version": int(version)}

    def handle_phone_ack(self, command_id: Optional[str], ok: bool, detail: str = "") -> Dict[str, Any]:
        if not command_id:
            return {"ok": False, "error": "missing command id"}
        removed: Optional[Dict[str, Any]] = None
        with self._lock:
            for idx, cmd in enumerate(self._commands):
                if cmd.get("id") == command_id:
                    removed = self._commands.pop(idx)
                    break
            waiter = self._waiters.pop(command_id, None)
        if waiter is not None:
            waiter["result"] = {"ok": bool(ok), "detail": detail}
            waiter["event"].set()
        if removed is None:
            return {"ok": False, "error": "unknown command id"}
        if removed.get("type") == "away_guard":
            version = int(removed.get("version") or 0)
            armed = bool(removed.get("armed"))
            if ok:
                self._applied_away_version = max(self._applied_away_version, version)
                self._applied_away_armed = armed
                with self._lock:
                    if self._queued_away_key == (version, armed):
                        self._queued_away_key = None
                ack_payload = {"version": version, "armed": armed, "status": "acked", "detail": detail or "phone away guard applied", "reachable": True}
            else:
                ack_payload = {"version": version, "armed": armed, "status": "unreachable", "detail": detail or "phone rejected away command", "reachable": False}
                with self._lock:
                    if self._queued_away_key == (version, armed):
                        self._queued_away_key = None
            self._send_with_outbox("away_ack", "/api/events/away/ack", ack_payload)
        return {"ok": True, "command_id": command_id}

    def handle_recognition_feedback(
        self,
        feedback_id: str,
        frame_id: Optional[str],
        action: str,
        track_id: Optional[str] = None,
        incident_id: Optional[str] = None,
        name: Optional[str] = None,
        profile_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        aliases = {"not_me": "dismiss", "false_alert": "dismiss", "owner": "approve", "me": "approve"}
        action = aliases.get(action, action)
        if action not in ("approve", "remove", "dismiss", "trusted", "known", "watch", "assign"):
            return {"ok": False, "error": f"unsupported feedback action: {action}"}
        cmd: Dict[str, Any] = {
            "type": "recognition_feedback",
            "feedback_id": feedback_id,
            "frame_id": frame_id,
            "track_id": track_id,
            "incident_id": incident_id,
            "action": action,
        }
        if name:
            cmd["name"] = str(name)
        if profile_id:
            cmd["profile_id"] = str(profile_id)
        cmd_id = self.queue_command(cmd)
        event = threading.Event()
        waiter = {"event": event, "result": None}
        with self._lock:
            self._waiters[cmd_id] = waiter
        if event.wait(timeout=self.ack_timeout_sec):
            res = waiter["result"] or {"ok": False, "detail": "no result"}
            return {"ok": bool(res.get("ok")), "detail": res.get("detail", "")}
        with self._lock:
            self._waiters.pop(cmd_id, None)
        # Keep the command queued so a reconnecting phone can process it later.
        return {"ok": False, "error": "phone did not acknowledge the face feedback request (queued for retry)"}

    # --------------------------------------------------- http server

    def process_http_request(
        self, method: str, path: str, headers: Dict[str, str], body: bytes
    ) -> Tuple[int, Dict[str, str], str]:
        resp_headers = {"Content-Type": "application/json; charset=utf-8"}
        clean = path.split("?", 1)[0]
        if method == "GET" and clean == "/health":
            return 200, resp_headers, json.dumps({"ok": True, "pending_commands": self.pending_command_count()})
        if method != "POST":
            return 404, resp_headers, json.dumps({"error": "not_found"})
        ok, reason, identity = self.verify_incoming(headers, body)
        if not ok:
            return 401, resp_headers, json.dumps({"ok": False, "error": reason})
        try:
            data = json.loads(body.decode("utf-8")) if body else {}
        except Exception:
            return 400, resp_headers, json.dumps({"ok": False, "error": "invalid_json"})
        if not isinstance(data, dict):
            return 400, resp_headers, json.dumps({"ok": False, "error": "invalid_json"})
        try:
            if clean == "/api/v1/connector/snapshot":
                res = self.request_snapshot(
                    str(data.get("incident_id") or ""), str(data.get("request_id") or "")
                )
            elif clean == "/api/v1/connector/away":
                res = self.set_away_desired(
                    bool(data.get("armed")), int(data.get("version") or 0), str(data.get("source") or "connector")
                )
            elif clean == "/api/v1/connector/recognition-feedback":
                res = self.handle_recognition_feedback(
                    str(data.get("feedback_id") or ""),
                    data.get("frame_id"),
                    str(data.get("action") or ""),
                    data.get("track_id"),
                    data.get("incident_id"),
                    data.get("name"),
                    data.get("profile_id"),
                )
            else:
                return 404, resp_headers, json.dumps({"ok": False, "error": "not_found"})
        except Exception as exc:
            return 500, resp_headers, json.dumps({"ok": False, "error": str(exc)})
        status = 200 if res.get("ok") else 502
        return status, resp_headers, json.dumps(res)

    async def _handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            raw_head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5.0)
            lines = raw_head.decode("latin-1").split("\r\n")
            if not lines or len(lines[0].split()) < 2:
                return
            method, path = lines[0].split()[0], lines[0].split()[1]
            headers: Dict[str, str] = {}
            for line in lines[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()
            content_len = 0
            try:
                content_len = int(headers.get("content-length", "0") or 0)
            except ValueError:
                content_len = 0
            if content_len > 8 * 1024 * 1024:
                reason = "Payload Too Large"
                body = json.dumps({"ok": False, "error": "payload_too_large"}).encode()
                writer.write(
                    f"HTTP/1.1 413 {reason}\r\nContent-Type: application/json\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode()
                    + body
                )
                await writer.drain()
                return
            body = await asyncio.wait_for(reader.readexactly(content_len), timeout=5.0) if content_len else b""
            status, resp_headers, resp_body = await asyncio.to_thread(
                self.process_http_request, method, path, headers, body
            )
            body_bytes = resp_body.encode("utf-8")
            reasons = {200: "OK", 400: "Bad Request", 401: "Unauthorized", 404: "Not Found", 413: "Payload Too Large", 500: "Internal Server Error", 502: "Bad Gateway"}
            head = f"HTTP/1.1 {status} {reasons.get(status, 'Error')}\r\n" + "".join(
                f"{k}: {v}\r\n" for k, v in resp_headers.items()
            ) + f"Content-Length: {len(body_bytes)}\r\nConnection: close\r\n\r\n"
            writer.write(head.encode("latin-1") + body_bytes)
            await writer.drain()
        except Exception:
            pass
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    async def start(self) -> None:
        if self._server is None:
            self._server = await asyncio.start_server(self._handle_client, self.host, self.port)
            log.info("Security bridge listening on http://%s:%d", self.host, self.port)
        if self._worker is None:
            self._stop.clear()
            self._worker = threading.Thread(target=self._worker_loop, daemon=True, name="thing-security-bridge")
            self._worker.start()

    async def stop(self) -> None:
        self._stop.set()
        if self._worker:
            self._worker.join(timeout=2.0)
            self._worker = None
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()
            self._server = None

    # --------------------------------------------------- away polling / worker

    def unified_away_payload(self) -> Dict[str, Any]:
        with self._lock:
            state = dict(self._connector_away)
        return {
            "armed": bool(state.get("armed", False)),
            "desired_armed": bool(state.get("desired_armed", state.get("armed", False))),
            "version": int(state.get("version") or 0),
            "status": str(state.get("status") or "unknown"),
            "fully_synchronized": bool(state.get("fully_synchronized", False)),
            "phone_applied_version": self._applied_away_version,
            "phone_applied_armed": self._applied_away_armed,
        }

    def machine_context_payload(self) -> Dict[str, Any]:
        with self._lock:
            return dict(self._machine_context)

    def poll_away_state(self) -> Dict[str, Any]:
        body = b""
        headers = self._sign_headers(body)
        req = urllib.request.Request(f"{self.connector_url}/api/events/away/state", headers=headers, method="GET")
        try:
            with urllib.request.urlopen(req, timeout=4.0) as resp:
                data = json.loads(resp.read().decode("utf-8", errors="replace"))
        except Exception as exc:
            return {"ok": False, "error": str(exc)}
        state = data.get("state") if isinstance(data, dict) else None
        if not isinstance(state, dict):
            return {"ok": False, "error": "invalid away state payload"}
        mctx = data.get("machine_context") if isinstance(data, dict) else None
        with self._lock:
            if isinstance(mctx, dict):
                self._machine_context = dict(mctx)
            self._connector_away = {
                "armed": bool(state.get("armed")),
                "desired_armed": bool(state.get("desired_armed", state.get("armed"))),
                "version": int(state.get("version") or 0),
                "status": str(state.get("status") or "unknown"),
                "fully_synchronized": bool(state.get("fully_synchronized")),
            }
        armed = bool(state.get("armed"))
        version = int(state.get("version") or 0)
        needs_apply = version > self._applied_away_version or (
            version == self._applied_away_version and self._applied_away_armed is not None and self._applied_away_armed != armed
        )
        if needs_apply and version > 0:
            self.set_away_desired(armed, version, source="connector-sync")
        return {"ok": True, "state": state}

    def _worker_loop(self) -> None:
        while not self._stop.is_set():
            try:
                self.flush_outbox()
            except Exception as exc:
                log.warning("Outbox flush failed: %s", exc)
            try:
                self.poll_away_state()
            except Exception as exc:
                log.warning("Away state poll failed: %s", exc)
            self._stop.wait(self.poll_sec)

    # ------------------------------------------------------------- diagnostics

    def status(self) -> Dict[str, Any]:
        return {
            "ok": True,
            "pending_commands": self.pending_command_count(),
            "outbox_pending": len(self._outbox),
            "unified_away": self.unified_away_payload(),
            "connector_url": self.connector_url,
        }
