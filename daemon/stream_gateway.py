"""Zero-trust camera stream gateway for the-the-thing daemon.

- Verifies single-use stream tickets offline with the-the-thing device secret
  (HMAC-SHA256) and confirms consumption with the connector (audit + single-use).
- Forwards binary JPEG frames from the phone over the existing paired link to
  one active viewer (lap-deck) on wss://host:27193/stream?ticket=...
- Frames are RAM-only and drop-oldest when the viewer is slow. Nothing is
  written to the outbox, evidence, or logs by this module.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import logging
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Awaitable, Callable, Dict, List, Optional, Tuple

log = logging.getLogger("the_thing.stream_gateway")

MAX_SIGNATURE_AGE_SEC = 300.0
MAX_FRAME_BYTES = 512 * 1024  # 512 KiB JPEG cap
FRAME_QUEUE_SIZE = 2


def sign_request(device_id: str, secret: str, timestamp: float, body: bytes) -> str:
    digest = hashlib.sha256(body or b"").hexdigest()
    message = f"{device_id}\n{int(timestamp)}\n{digest}".encode("utf-8")
    return hmac.new(secret.encode("utf-8"), message, hashlib.sha256).hexdigest()


class StreamGateway:
    def __init__(
        self,
        *,
        devices_path: Path | str,
        device_id: str = "the-thing",
        connector_url: str = "http://127.0.0.1:8765",
        connector_secret_path: Optional[Path | str] = None,
        connect_ttl_sec: float = 60.0,
        max_duration_sec: float = 180.0,
        consent_timeout_sec: float = 20.0,
        on_phone_stop: Optional[Callable[[str, str], Awaitable[None]]] = None,
    ) -> None:
        self.devices_path = Path(devices_path).expanduser()
        self.device_id = device_id
        self.connector_url = connector_url.rstrip("/")
        self.connector_secret_path = (
            Path(connector_secret_path).expanduser() if connector_secret_path else None
        )
        self.connect_ttl_sec = float(connect_ttl_sec)
        self.max_duration_sec = min(300.0, float(max_duration_sec))
        self.consent_timeout_sec = float(consent_timeout_sec)
        self.on_phone_stop = on_phone_stop

        self._lock = threading.RLock()
        self._seen_tickets: Dict[str, float] = {}
        self._pending_reports: List[Tuple[str, Dict[str, Any]]] = []

        self._session: Optional[Dict[str, Any]] = None
        self._close_lock = asyncio.Lock()
        self.consent_mode = "always"
        self.last_denial: str = ""

    # ---------------------------------------------------------------- credentials

    def _secret(self) -> str:
        try:
            if self.devices_path.is_file():
                data = json.loads(self.devices_path.read_text(encoding="utf-8"))
                if isinstance(data, dict) and data.get(self.device_id):
                    return str(data[self.device_id])
        except Exception as exc:
            log.warning("Could not read mesh device registry: %s", exc)
        if self.connector_secret_path and self.connector_secret_path.is_file():
            return self.connector_secret_path.read_text(encoding="utf-8").strip()
        return ""

    def _post(self, path: str, payload: Dict[str, Any], timeout: float = 3.0) -> Dict[str, Any]:
        secret = self._secret()
        if not secret:
            return {"ok": False, "error": "device_secret_missing"}
        body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        ts = time.time()
        headers = {
            "Content-Type": "application/json",
            "X-Device-Id": self.device_id,
            "X-Device-Timestamp": str(int(ts)),
            "X-Device-Signature": sign_request(self.device_id, secret, ts, body),
        }
        req = urllib.request.Request(
            f"{self.connector_url}{path}", data=body, headers=headers, method="POST"
        )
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

    # ---------------------------------------------------------------- ticket check

    def verify_offline(self, ticket: str, now: Optional[float] = None) -> Tuple[bool, Dict[str, Any], str]:
        """Verify ticket format, signature, target and time bounds (no network)."""
        current = time.time() if now is None else float(now)
        raw_ticket = str(ticket or "").strip()
        if not raw_ticket or "." not in raw_ticket:
            return False, {}, "ticket_invalid"
        b64, sig = raw_ticket.rsplit(".", 1)
        if len(sig) != 64:
            return False, {}, "ticket_invalid"
        try:
            raw = base64.urlsafe_b64decode(b64 + "=" * (-len(b64) % 4))
            payload = json.loads(raw.decode("utf-8"))
        except Exception:
            return False, {}, "ticket_invalid"
        if not isinstance(payload, dict) or payload.get("v") != 1:
            return False, {}, "ticket_invalid"
        if payload.get("target") != self.device_id:
            return False, payload, "wrong_target"
        if payload.get("requester") != "lap-deck":
            return False, payload, "wrong_requester"
        if payload.get("transport") != "mjpeg-wss":
            return False, payload, "ticket_invalid"
        secret = self._secret()
        if not secret:
            return False, payload, "ticket_invalid"
        expected = hmac.new(secret.encode("utf-8"), raw, hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, sig.lower()):
            return False, payload, "ticket_invalid"
        ticket_id = str(payload.get("ticket_id") or "")
        session_id = str(payload.get("session_id") or "")
        if not ticket_id or not session_id:
            return False, payload, "ticket_invalid"
        try:
            expires = float(payload.get("connect_expires_at"))
            max_dur = int(payload.get("max_duration_sec"))
        except (TypeError, ValueError):
            return False, payload, "ticket_invalid"
        if max_dur <= 0 or max_dur > 300:
            return False, payload, "ticket_invalid"
        if current > expires:
            return False, payload, "ticket_expired"
        with self._lock:
            cutoff = current - 400.0
            for tid in [k for k, seen in self._seen_tickets.items() if seen < cutoff]:
                self._seen_tickets.pop(tid, None)
            if ticket_id in self._seen_tickets:
                return False, payload, "ticket_used"
        return True, payload, ""

    def validate_and_consume(self, ticket: str) -> Dict[str, Any]:
        """Offline verify + connector consume. Fails closed if connector is unreachable."""
        ok, payload, error = self.verify_offline(ticket)
        ticket_id = str(payload.get("ticket_id") or "")
        if not ok:
            self.last_denial = error
            if ticket_id:
                self.report_denied(ticket_id, error, session_id=str(payload.get("session_id") or ""))
            return {"ok": False, "error": error, "ticket_id": ticket_id, "session_id": payload.get("session_id")}
        res = self._post("/api/events/stream/consume", {"ticket_id": ticket_id})
        if not res.get("ok"):
            reason = str(res.get("error") or "connector_unavailable")
            if reason in ("ticket_used", "ticket_invalid", "ticket_expired", "wrong_target", "stream_busy"):
                return {"ok": False, "error": reason, "ticket_id": ticket_id, "session_id": payload.get("session_id")}
            # Connector unreachable: fail closed.
            self.report_denied(ticket_id, "connector_unavailable", session_id=str(payload.get("session_id") or ""))
            return {"ok": False, "error": "connector_unavailable", "ticket_id": ticket_id}
        with self._lock:
            self._seen_tickets[ticket_id] = time.time()
        return {
            "ok": True,
            "ticket_id": ticket_id,
            "session_id": str(payload.get("session_id") or ""),
            "requester": str(payload.get("requester") or ""),
            "max_duration_sec": min(int(payload.get("max_duration_sec")), int(self.max_duration_sec)),
        }

    # -------------------------------------------------------------------- reports

    def _report(self, path: str, payload: Dict[str, Any]) -> None:
        res = self._post(path, payload)
        if not res.get("ok"):
            with self._lock:
                self._pending_reports.append((path, payload))
                self._pending_reports = self._pending_reports[-50:]

    def flush_pending(self) -> None:
        with self._lock:
            pending = list(self._pending_reports)
        remaining: List[Tuple[str, Dict[str, Any]]] = []
        for path, payload in pending:
            res = self._post(path, payload)
            if not res.get("ok") and res.get("status") not in (400, 403, 404):
                remaining.append((path, payload))
        with self._lock:
            self._pending_reports = remaining

    def report_denied(self, ticket_id: str, reason: str, *, session_id: str = "") -> None:
        self._report(
            "/api/events/stream/denied",
            {"ticket_id": ticket_id, "session_id": session_id, "reason": reason[:64]},
        )

    def report_stop(self, ticket_id: str, reason: str) -> None:
        self._report(
            "/api/events/stream/stop",
            {"ticket_id": ticket_id, "reason": reason[:64]},
        )

    def heartbeat(self, status: Dict[str, Any]) -> Dict[str, Any]:
        self.flush_pending()
        payload = dict(status)
        payload["stream_active"] = self.is_active
        payload["stream_session_id"] = self.active_session_id
        payload["consent_mode"] = self.consent_mode
        return self._post("/api/events/watcher-heartbeat", payload)

    # -------------------------------------------------------------------- session

    @property
    def is_active(self) -> bool:
        return self._session is not None

    @property
    def active_session_id(self) -> Optional[str]:
        session = self._session
        return str(session["session_id"]) if session else None

    @property
    def active_ticket_id(self) -> Optional[str]:
        session = self._session
        return str(session["ticket_id"]) if session else None

    async def open_session(self, viewer_ws: Any, ticket: Dict[str, Any]) -> bool:
        if self._session is not None:
            return False
        queue: asyncio.Queue = asyncio.Queue(maxsize=FRAME_QUEUE_SIZE)
        session: Dict[str, Any] = {
            "viewer": viewer_ws,
            "queue": queue,
            "send_lock": asyncio.Lock(),
            "ticket_id": ticket["ticket_id"],
            "session_id": ticket["session_id"],
            "started_at": time.monotonic(),
            "max_duration_sec": float(ticket["max_duration_sec"]),
            "done": asyncio.Event(),
            "closed": False,
        }
        self._session = session
        session["sender"] = asyncio.create_task(self._sender_loop(session))
        session["ttl"] = asyncio.create_task(self._ttl_loop(session))
        return True

    async def _sender_loop(self, session: Dict[str, Any]) -> None:
        try:
            while not session["closed"]:
                frame = await session["queue"].get()
                if frame is None:
                    break
                async with session["send_lock"]:
                    if session["closed"]:
                        break
                    await session["viewer"].send(frame)
        except asyncio.CancelledError:
            return
        except Exception:
            await self.close_session("viewer_disconnected")

    async def send_viewer_json(self, payload: Dict[str, Any]) -> bool:
        """Send a control/metadata JSON message to the active viewer, serialized with frames."""
        session = self._session
        if session is None or session["closed"]:
            return False
        try:
            text = json.dumps(payload)
            async with session["send_lock"]:
                if session["closed"]:
                    return False
                await session["viewer"].send(text)
            return True
        except Exception:
            return False

    async def _ttl_loop(self, session: Dict[str, Any]) -> None:
        deadline = session["started_at"] + session["max_duration_sec"]
        try:
            while not session["closed"]:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    await self.close_session("max_duration_reached")
                    return
                await asyncio.sleep(min(remaining, 1.0))
        except asyncio.CancelledError:
            return

    def push_frame(self, data: bytes) -> bool:
        """Queue a JPEG frame for the active viewer, dropping the oldest when full."""
        session = self._session
        if session is None or session["closed"]:
            return False
        if len(data) < 2 or len(data) > MAX_FRAME_BYTES:
            return False
        queue: asyncio.Queue = session["queue"]
        while queue.full():
            try:
                queue.get_nowait()
            except asyncio.QueueEmpty:
                break
        try:
            queue.put_nowait(data)
        except asyncio.QueueFull:
            return False
        return True

    async def close_session(self, reason: str) -> None:
        async with self._close_lock:
            session = self._session
            if session is None or session["closed"]:
                return
            session["closed"] = True
            self._session = None
            for task_key in ("sender", "ttl"):
                task = session.get(task_key)
                if task and not task.done():
                    task.cancel()
            try:
                await session["viewer"].send(
                    json.dumps({"type": "stream_stopped", "reason": reason, "session_id": session["session_id"]})
                )
            except Exception:
                pass
            try:
                await session["viewer"].close(code=1000, reason=reason[:120])
            except Exception:
                pass
            session["done"].set()
        if reason.startswith("consent_"):
            self.report_denied(session["ticket_id"], reason, session_id=session["session_id"])
        else:
            self.report_stop(session["ticket_id"], reason)
        if self.on_phone_stop:
            try:
                await self.on_phone_stop(reason, session["session_id"])
            except Exception:
                pass

    async def wait_closed(self) -> None:
        session = self._session
        if session is not None:
            await session["done"].wait()
