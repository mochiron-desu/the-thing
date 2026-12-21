from __future__ import annotations

import asyncio
import json
import logging
import os
import ssl
import urllib.error
import urllib.request
from collections import deque
from pathlib import Path
from typing import Any, Deque, Dict, Optional

import websockets

from daemon.events import CollectorHealth

log = logging.getLogger("the_thing.relay")

DEFAULT_RELAY_ENV = Path("~/.config/the-thing/relay.env").expanduser()


def _load_relay_env(env_path: Path = DEFAULT_RELAY_ENV) -> Dict[str, str]:
    out: Dict[str, str] = {}
    if not env_path.is_file():
        return out
    try:
        for line in env_path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            out[k.strip()] = v.strip().strip('"').strip("'")
    except Exception:
        pass
    return out


def _post_local_alert(
    local_url: str,
    payload: Dict[str, Any],
    client_ip: str,
    delivery_id: str,
    timeout: float = 3.0,
) -> int:
    body = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(
        local_url,
        data=body,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "X-Forwarded-For": client_ip,
            "CF-Connecting-IP": client_ip,
            "X-Relay-Delivery-ID": delivery_id,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return int(resp.status)
    except urllib.error.HTTPError as err:
        return int(err.code)


class CloudflareRelayClient:
    """
    Maintains an outbound WSS connection to the Cloudflare Worker Durable Object
    (`wss://<worker>.workers.dev/connect`), forwards alerts to `127.0.0.1:27191`,
    preserves `CF-Connecting-IP`/`X-Forwarded-For` and `X-Relay-Delivery-ID`,
    and ACKs only after local delivery succeeds.
    """

    def __init__(
        self,
        health: Optional[CollectorHealth] = None,
        relay_url: str = "",
        relay_token: str = "",
        local_alert_url: str = "http://127.0.0.1:27191/api/v1/alert",
        env_path: Path = DEFAULT_RELAY_ENV,
    ) -> None:
        self.health = health
        file_env = _load_relay_env(env_path)
        self.relay_url = (relay_url or os.environ.get("RELAY_URL") or file_env.get("RELAY_URL") or "").strip()
        self.relay_token = (relay_token or os.environ.get("RELAY_TOKEN") or file_env.get("RELAY_TOKEN") or "").strip()
        self.local_alert_url = (local_alert_url or os.environ.get("LOCAL_ALERT_URL") or file_env.get("LOCAL_ALERT_URL") or "http://127.0.0.1:27191/api/v1/alert").strip()
        self._task: Optional[asyncio.Task[None]] = None
        self._ws: Optional[Any] = None
        self._send_lock = asyncio.Lock()
        self._current_status: Optional[str] = None
        self._last_sent_status: Optional[tuple[str, str]] = None
        self._pending_dismissals: Deque[str] = deque(maxlen=32)

    @property
    def configured(self) -> bool:
        return bool(self.relay_url.startswith("wss://") and self.relay_token)

    def start(self) -> None:
        if not self.configured:
            if self.health:
                self.health.record_ok(0.0, "unconfigured (waiting for RELAY_URL/RELAY_TOKEN)")
            return
        if self._task is None:
            self._task = asyncio.create_task(self._loop())

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            self._task = None

    async def _send_json(self, ws: Any, payload: Dict[str, Any]) -> None:
        raw = json.dumps(payload)
        async with self._send_lock:
            await ws.send(raw)

    async def _flush_pending_dismissals(self) -> None:
        while self._pending_dismissals and self._ws is not None:
            delivery_id = self._pending_dismissals[0]
            try:
                await self._send_json(self._ws, {"type": "dismiss", "id": delivery_id})
                self._pending_dismissals.popleft()
                log.info("Relay alert %s dismissed (sent)", delivery_id)
            except Exception as exc:
                log.warning("Failed to send dismiss for %s (will retry): %s", delivery_id, exc)
                break

    async def send_dismiss(self, delivery_id: str) -> None:
        if not delivery_id:
            return
        if delivery_id not in self._pending_dismissals:
            self._pending_dismissals.append(delivery_id)
        await self._flush_pending_dismissals()

    async def send_status(self, status: str, activity: str = "") -> None:
        self._current_status = status
        state = (status, activity)
        if self._ws is None or state == self._last_sent_status:
            return
        try:
            await self._send_json(self._ws, {"type": "status", "status": status, "activity": activity})
            self._last_sent_status = state
        except Exception as exc:
            log.warning("Failed to send status %s: %s", status, exc)

    async def _handle_message(self, ws: Any, raw: str | bytes) -> None:
        if isinstance(raw, bytes):
            raw = raw.decode("utf-8", errors="replace")
        msg = json.loads(raw)
        if not isinstance(msg, dict) or msg.get("type") != "alert":
            return

        alert_id = str(msg.get("id") or "")
        client_ip = str(msg.get("clientIp") or "127.0.0.1")
        payload = msg.get("payload")
        if not alert_id or not isinstance(payload, dict):
            return

        status = await asyncio.to_thread(
            _post_local_alert,
            self.local_alert_url,
            payload,
            client_ip,
            alert_id,
        )
        # Ack on 2xx or permanent 4xx (malformed/rate-limited) so bad messages don't poison the queue
        if 200 <= status < 300 or status in (400, 413, 415, 429):
            await self._send_json(ws, {"type": "ack", "id": alert_id})
            if self.health:
                self.health.event_count += 1
                self.health.record_ok(0.5, f"relayed {alert_id} (HTTP {status})")
            log.info("Relay alert %s -> HTTP %d (acked)", alert_id, status)
        else:
            raise RuntimeError(f"Local alert API returned HTTP {status}")

    async def _loop(self) -> None:
        backoff = 2.0
        ssl_ctx = ssl.create_default_context()
        while True:
            try:
                log.info("Connecting to Cloudflare relay %s...", self.relay_url)
                async with websockets.connect(
                    self.relay_url,
                    additional_headers={"Authorization": f"Bearer {self.relay_token}"},
                    ssl=ssl_ctx,
                    ping_interval=25,
                    ping_timeout=10,
                    open_timeout=10,
                ) as ws:
                    log.info("Connected to Cloudflare relay")
                    self._ws = ws
                    self._last_sent_status = None
                    backoff = 2.0
                    if self.health:
                        self.health.record_ok(0.5, "connected")
                    if self._current_status:
                        await self.send_status(self._current_status)
                    await self._flush_pending_dismissals()
                    try:
                        async for raw in ws:
                            await self._handle_message(ws, raw)
                    finally:
                        self._ws = None
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.warning("Cloudflare relay error: %s (retrying in %.0fs)", exc, backoff)
                if self.health:
                    self.health.record_error(str(exc))
                await asyncio.sleep(backoff)
                backoff = min(60.0, backoff * 2.0)
