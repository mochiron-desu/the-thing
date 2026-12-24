from __future__ import annotations

import asyncio
import hmac
import ipaddress
import json
import logging
import time
import uuid
from collections import deque
from typing import Any, Deque, Dict, List, Optional, Set, Tuple

from daemon.events import CollectorHealth, EventBus, NormalizedEvent
from daemon.telemetry import TelemetrySnapshot
from daemon.watchers.antigravity import AntigravityStatus
from daemon.watchers.media import MediaStatus

log = logging.getLogger("the_thing.web_trigger")

ALLOWED_MSG_CHARS = set("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 !?:.,'-/")


def sanitize_led_message(raw: Any, default: str = "ALERT!") -> str:
    if not isinstance(raw, str):
        return default
    cleaned = "".join(ch for ch in raw.strip().upper() if ch in ALLOWED_MSG_CHARS)
    cleaned = " ".join(cleaned.split())[:24]
    return cleaned or default


class WebTriggerServer:
    """
    Hardened local HTTP/1.1 endpoint (bound to 127.0.0.1 by default) that accepts
    POST /api/v1/alert from a reverse tunnel (e.g. Cloudflare Tunnel / Tailscale Funnel)
    backing a static GitHub Pages button, with strict body limits, sanitization,
    CORS allowlisting, and per-IP + global rate limiting.
    """

    def __init__(
        self,
        bus: EventBus,
        health: Optional[CollectorHealth] = None,
        host: str = "127.0.0.1",
        port: int = 27191,
        allowed_origins: Optional[List[str]] = None,
        default_ttl_sec: float = 0.0,
        per_ip_limit: int = 1,
        per_ip_window_sec: float = 60.0,
        global_cooldown_sec: float = 6.0,
        shared_secret: Optional[str] = None,
    ) -> None:
        self.bus = bus
        self.health = health
        self.host = host
        self.port = port
        self.allowed_origins: Set[str] = set(allowed_origins or ["https://mochiron-desu.github.io", "http://localhost", "http://127.0.0.1"])
        self.default_ttl_sec = default_ttl_sec
        self.per_ip_limit = per_ip_limit
        self.per_ip_window_sec = per_ip_window_sec
        self.global_cooldown_sec = global_cooldown_sec
        self.shared_secret = shared_secret or None

        self._server: Optional[asyncio.AbstractServer] = None
        self._ip_hits: Dict[str, Deque[float]] = {}
        self._last_global_trigger: float = 0.0
        self._seen_deliveries: Deque[str] = deque(maxlen=128)

        self._alert_active_until: Optional[float] = None
        self._alert_text: str = "ALERT!"
        self._alert_id: Optional[str] = None
        self._alert_buzzer: bool = True
        self._active_delivery_id: Optional[str] = None
        self._toast: Optional[Dict[str, Any]] = None

    def start(self) -> None:
        if self._server is None:
            asyncio.create_task(self._start_server())

    async def stop(self) -> None:
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()
            self._server = None

    async def _start_server(self) -> None:
        try:
            self._server = await asyncio.start_server(self._handle_client, self.host, self.port)
            log.info("Web trigger HTTP listener active on http://%s:%d", self.host, self.port)
            if self.health:
                self.health.record_ok(0.1, f"http://{self.host}:{self.port}")
        except Exception as exc:
            log.warning("Web trigger HTTP failed to start: %s", exc)
            if self.health:
                self.health.record_error(str(exc))

    def dismiss_alert(self) -> Optional[str]:
        delivery_id = self._active_delivery_id
        self._alert_active_until = None
        self._alert_id = None
        self._active_delivery_id = None
        return delivery_id

    def trigger_alert(
        self,
        message: str = "ALERT!",
        ttl_sec: Optional[float] = None,
        buzzer: bool = True,
        now: Optional[float] = None,
        delivery_id: Optional[str] = None,
    ) -> str:
        ts = time.time() if now is None else now
        safe_msg = sanitize_led_message(message, "ALERT!")
        raw_ttl = self.default_ttl_sec if ttl_sec is None else float(ttl_sec)
        if raw_ttl <= 0.0:
            self._alert_active_until = None
            ev_ttl = 6.0
        else:
            ttl = max(3.0, min(3600.0, raw_ttl))
            self._alert_active_until = ts + ttl
            ev_ttl = min(ttl, 6.0)
        aid = uuid.uuid4().hex[:10]
        self._alert_text = safe_msg
        self._alert_id = aid
        self._alert_buzzer = bool(buzzer)
        self._active_delivery_id = delivery_id or None
        self.bus.emit(
            NormalizedEvent(
                "web.alert",
                "web_trigger",
                {"text": safe_msg, "id": aid},
                priority=88,
                ttl_sec=ev_ttl,
            )
        )
        if self.health:
            self.health.event_count += 1
            self.health.record_ok(0.1, f"alert={safe_msg}")
        return aid

    def queue_toast(
        self,
        app: str = "The Thing",
        title: str = "Notification",
        text: str = "",
        seconds: float = 6.0,
        wake: bool = False,
        now: Optional[float] = None,
    ) -> Dict[str, Any]:
        """Queue a short watch-style notification card for the phone."""
        ts = time.time() if now is None else now
        ttl = max(1.0, min(60.0, float(seconds or 6.0)))
        clean_app = " ".join(str(app or "The Thing").split())[:32]
        clean_title = " ".join(str(title or "Notification").split())[:80]
        clean_text = " ".join(str(text or "").split())[:280]
        item = {
            "id": uuid.uuid4().hex[:10],
            "app": clean_app,
            "title": clean_title,
            "text": clean_text,
            "wake": bool(wake),
            "created_at": round(ts, 2),
            "expires_at": round(ts + ttl, 2),
            "locked": False,
        }
        self._toast = item
        if self.health:
            self.health.event_count += 1
            self.health.record_ok(0.1, f"toast={clean_title}")
        return item

    def toast_state(self, now: Optional[float] = None, redact: bool = False) -> Optional[Dict[str, Any]]:
        ts = time.time() if now is None else now
        item = self._toast
        if item is None:
            return None
        if ts >= float(item.get("expires_at", 0.0)):
            self._toast = None
            return None
        if redact:
            # Never send private text to the phone while the laptop is locked.
            return {
                "id": item["id"],
                "app": "Notification",
                "title": "New notification",
                "text": "",
                "wake": bool(item.get("wake", False)),
                "expires_at": item["expires_at"],
                "locked": True,
            }
        return dict(item)

    def led_board_state(
        self,
        snap: TelemetrySnapshot,
        agy: AntigravityStatus,
        media: MediaStatus,
        connector: Optional[Dict[str, Any]] = None,
        now: Optional[float] = None,
        info_override: Optional[str] = None,
    ) -> Dict[str, Any]:
        ts = time.time() if now is None else now
        if self._alert_id is not None and (self._alert_active_until is None or ts < self._alert_active_until):
            return {
                "mode": "alert",
                "text": self._alert_text,
                "alert_id": self._alert_id,
                "buzzer": self._alert_buzzer and not snap.mic_active,
            }

        self._alert_id = None
        self._active_delivery_id = None
        if snap.screen_locked or snap.system_suspending:
            return {"mode": "off", "text": "", "alert_id": None, "buzzer": False}

        if info_override:
            return {"mode": "info", "text": sanitize_led_message(info_override, "THING"), "alert_id": None, "buzzer": False}

        # Ambient informative LED ticker derived from live telemetry
        if snap.mic_active:
            text = "ON CALL"
        elif agy.state == "approval_needed":
            text = "APPROVE"
        elif snap.build_status == "failed" or snap.test_status == "failed":
            text = "FAIL!"
        elif snap.build_status == "running":
            text = "BUILD..."
        elif agy.state == "working":
            text = "CODING"
        elif media.playing:
            text = "MUSIC"
        elif connector and connector.get("available") and any(not n.get("online", True) for n in connector.get("nodes", [])):
            text = "MESH!"
        else:
            text = f"CPU {int(round(snap.cpu_percent))}%"

        return {"mode": "info", "text": text, "alert_id": None, "buzzer": False}

    def _cors_origin(self, origin: Optional[str]) -> Optional[str]:
        if not origin:
            return None
        clean = origin.strip().rstrip("/")
        if "*" in self.allowed_origins:
            return clean
        if clean in self.allowed_origins:
            return clean
        if clean.startswith("http://localhost:") or clean.startswith("http://127.0.0.1:"):
            if "http://localhost" in self.allowed_origins or "http://127.0.0.1" in self.allowed_origins:
                return clean
        return None

    @staticmethod
    def _resolve_client_ip(headers: Dict[str, str], peer_ip: str) -> str:
        try:
            is_local = ipaddress.ip_address(peer_ip).is_loopback
        except ValueError:
            is_local = False

        if is_local:
            for h_name in ("cf-connecting-ip", "x-forwarded-for"):
                raw = headers.get(h_name, "")
                if raw:
                    candidate = raw.split(",")[0].strip()
                    try:
                        return str(ipaddress.ip_address(candidate))
                    except ValueError:
                        continue
        return peer_ip or "unknown"

    def _check_rate_limit(self, client_ip: str, now: float) -> bool:
        if (now - self._last_global_trigger) < self.global_cooldown_sec:
            return False
        hits = self._ip_hits.setdefault(client_ip, deque(maxlen=max(4, self.per_ip_limit * 2)))
        cutoff = now - self.per_ip_window_sec
        while hits and hits[0] < cutoff:
            hits.popleft()
        if len(hits) >= self.per_ip_limit:
            return False
        hits.append(now)
        self._last_global_trigger = now
        if len(self._ip_hits) > 256:
            self._ip_hits = {ip: dq for ip, dq in self._ip_hits.items() if dq and dq[-1] >= cutoff}
        return True

    def process_http_request(
        self,
        method: str,
        path: str,
        headers: Dict[str, str],
        body: bytes,
        peer_ip: str = "127.0.0.1",
        now: Optional[float] = None,
    ) -> Tuple[int, Dict[str, str], str]:
        ts = time.time() if now is None else now
        cors = self._cors_origin(headers.get("origin"))
        resp_headers = {
            "Content-Type": "application/json; charset=utf-8",
            "X-Content-Type-Options": "nosniff",
            "Cache-Control": "no-store",
            "Connection": "close",
        }
        if cors:
            resp_headers["Access-Control-Allow-Origin"] = cors
            resp_headers["Vary"] = "Origin"

        clean_path = path.split("?", 1)[0]

        if method == "OPTIONS":
            if cors:
                resp_headers["Access-Control-Allow-Methods"] = "POST, GET, OPTIONS"
                resp_headers["Access-Control-Allow-Headers"] = "Content-Type, X-Thing-Token, X-Thing-Passcode, X-Thing-Session"
                resp_headers["Access-Control-Max-Age"] = "600"
            return 204, resp_headers, ""

        if method == "GET" and clean_path == "/health":
            return 200, resp_headers, json.dumps({"ok": True})

        is_notify = clean_path == "/api/v1/notify"
        if method != "POST" or (clean_path != "/api/v1/alert" and not is_notify):
            return 404, resp_headers, json.dumps({"error": "not_found"})

        max_body = 4096 if is_notify else 1024
        if len(body) > max_body:
            return 413, resp_headers, json.dumps({"error": "payload_too_large"})

        if self.shared_secret:
            supplied = headers.get("x-thing-token", "").strip()
            if not hmac.compare_digest(supplied, self.shared_secret):
                return 401, resp_headers, json.dumps({"error": "unauthorized"})

        ctype = headers.get("content-type", "").lower()
        if "application/json" not in ctype:
            return 415, resp_headers, json.dumps({"error": "unsupported_media_type"})

        try:
            data = json.loads(body.decode("utf-8")) if body else {}
        except Exception:
            return 400, resp_headers, json.dumps({"error": "invalid_json"})

        if not isinstance(data, dict):
            return 400, resp_headers, json.dumps({"error": "invalid_json"})

        if is_notify:
            delivery_id = headers.get("x-relay-delivery-id", "").strip()[:64]
            if delivery_id and delivery_id in self._seen_deliveries:
                return 200, resp_headers, json.dumps({"ok": True, "deduplicated": True})
            try:
                is_loopback = ipaddress.ip_address(peer_ip).is_loopback
            except ValueError:
                is_loopback = False
            is_local_script = bool(is_loopback and not headers.get("origin") and not headers.get("x-forwarded-for") and not headers.get("cf-connecting-ip"))
            if not is_local_script:
                client_ip = self._resolve_client_ip(headers, peer_ip)
                if not self._check_rate_limit(client_ip, ts):
                    return 429, resp_headers, json.dumps({"error": "rate_limited"})
            if delivery_id:
                self._seen_deliveries.append(delivery_id)
            title = str(data.get("title") or "Notification")
            app = str(data.get("app") or "The Thing")
            text = str(data.get("text") or data.get("body") or "")
            try:
                seconds = float(data.get("seconds", 6.0) or 6.0)
            except Exception:
                seconds = 6.0
            item = self.queue_toast(app=app, title=title, text=text, seconds=seconds, wake=bool(data.get("wake", True)), now=ts)
            return 200, resp_headers, json.dumps({"ok": True, "id": item["id"]})

        kind = str(data.get("kind", "alert")).lower()
        if kind not in ("alert", "ping"):
            return 400, resp_headers, json.dumps({"error": "invalid_kind"})

        delivery_id = headers.get("x-relay-delivery-id", "").strip()[:64]
        if delivery_id and delivery_id in self._seen_deliveries:
            return 200, resp_headers, json.dumps({"ok": True, "deduplicated": True})

        try:
            is_loopback = ipaddress.ip_address(peer_ip).is_loopback
        except ValueError:
            is_loopback = False
        is_trusted_relay = bool(is_loopback and delivery_id and not headers.get("origin"))

        client_ip = self._resolve_client_ip(headers, peer_ip)
        if not is_trusted_relay and not self._check_rate_limit(client_ip, ts):
            return 429, resp_headers, json.dumps({"error": "rate_limited"})

        if delivery_id:
            self._seen_deliveries.append(delivery_id)

        default_msg = "ALERT!" if kind == "alert" else "PING!"
        msg = sanitize_led_message(data.get("message"), default_msg)
        alias = sanitize_led_message(data.get("alias"), "")[:8]
        if alias:
            msg = f"{alias}: {msg}"[:24]
        ttl: Optional[float] = None
        if "ttl_sec" in data and data.get("ttl_sec") is not None:
            try:
                raw_ttl = float(data["ttl_sec"])
                ttl = 0.0 if raw_ttl <= 0.0 else max(3.0, min(3600.0, raw_ttl))
            except Exception:
                ttl = None

        self.trigger_alert(
            message=msg,
            ttl_sec=ttl,
            buzzer=(kind == "alert"),
            now=ts,
            delivery_id=delivery_id or None,
        )
        return 200, resp_headers, json.dumps({"ok": True})

    async def _handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            raw_head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=3.0)
            if len(raw_head) > 4096:
                await self._write_response(writer, 431, {"Content-Type": "application/json", "Connection": "close"}, '{"error":"headers_too_large"}')
                return

            lines = raw_head.decode("latin-1", errors="replace").split("\r\n")
            req_line = lines[0].split(" ")
            if len(req_line) < 2:
                await self._write_response(writer, 400, {"Content-Type": "application/json", "Connection": "close"}, '{"error":"bad_request"}')
                return
            method, path = req_line[0].upper(), req_line[1]

            headers: Dict[str, str] = {}
            for line in lines[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()

            content_len = 0
            if "content-length" in headers:
                try:
                    content_len = max(0, int(headers["content-length"]))
                except ValueError:
                    await self._write_response(writer, 400, {"Content-Type": "application/json", "Connection": "close"}, '{"error":"bad_content_length"}')
                    return

            path_only = path.split("?", 1)[0]
            max_body = 4096 if path_only == "/api/v1/notify" else 1024
            if content_len > max_body:
                await self._write_response(writer, 413, {"Content-Type": "application/json", "Connection": "close"}, '{"error":"payload_too_large"}')
                return

            body = await asyncio.wait_for(reader.readexactly(content_len), timeout=3.0) if content_len > 0 else b""
            peer = writer.get_extra_info("peername")
            peer_ip = str(peer[0]) if isinstance(peer, tuple) and peer else "127.0.0.1"

            status, resp_headers, resp_body = self.process_http_request(method, path, headers, body, peer_ip=peer_ip)
            await self._write_response(writer, status, resp_headers, resp_body)
        except (asyncio.TimeoutError, asyncio.IncompleteReadError, asyncio.LimitOverrunError):
            pass
        except Exception:
            pass
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    @staticmethod
    async def _write_response(writer: asyncio.StreamWriter, status: int, headers: Dict[str, str], body: str) -> None:
        reasons = {
            200: "OK",
            204: "No Content",
            400: "Bad Request",
            401: "Unauthorized",
            404: "Not Found",
            413: "Payload Too Large",
            415: "Unsupported Media Type",
            429: "Too Many Requests",
            431: "Request Header Fields Too Large",
        }
        body_bytes = body.encode("utf-8")
        headers = dict(headers)
        headers["Content-Length"] = str(len(body_bytes))
        head = f"HTTP/1.1 {status} {reasons.get(status, 'Error')}\r\n" + "".join(
            f"{k}: {v}\r\n" for k, v in headers.items()
        ) + "\r\n"
        writer.write(head.encode("latin-1") + body_bytes)
        await writer.drain()
