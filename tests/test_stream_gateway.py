from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import tempfile
import time
import unittest
from pathlib import Path

from daemon.stream_gateway import StreamGateway


def make_ticket(secret: str, payload: dict) -> str:
    raw = json.dumps(payload, separators=(",", ":"), sort_keys=True).encode()
    b64 = base64.urlsafe_b64encode(raw).decode().rstrip("=")
    sig = hmac.new(secret.encode(), raw, hashlib.sha256).hexdigest()
    return f"{b64}.{sig}"


def payload(**overrides):
    now = time.time()
    out = {
        "v": 1,
        "ticket_id": "st-test-1",
        "session_id": "sess-1",
        "requester": "lap-deck",
        "target": "the-thing",
        "transport": "mjpeg-wss",
        "iat": now,
        "connect_expires_at": now + 60,
        "max_duration_sec": 180,
    }
    out.update(overrides)
    return out


class FakeViewer:
    def __init__(self):
        self.sent = []
        self.closed = None

    async def send(self, data):
        self.sent.append(data)

    async def close(self, code=1000, reason=""):
        self.closed = (code, reason)


class StreamGatewayTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.devices = root / "devices.json"
        self.devices.write_text(json.dumps({"the-thing": "thing-secret", "lap-deck": "deck-secret"}))
        self.gateway = StreamGateway(
            devices_path=self.devices,
            connector_url="http://127.0.0.1:9",
            max_duration_sec=180,
        )
        self.calls = []
        self.gateway._post = lambda path, data, timeout=3.0: (
            self.calls.append((path, dict(data))) or {"ok": True}
        )

    def tearDown(self):
        self.tmp.cleanup()

    def test_ticket_checks(self):
        good = make_ticket("thing-secret", payload())
        ok, data, err = self.gateway.verify_offline(good)
        self.assertTrue(ok, err)
        self.assertEqual(data["session_id"], "sess-1")

        # Tampered signature / wrong signer
        ok, _, err = self.gateway.verify_offline(make_ticket("wrong", payload()))
        self.assertFalse(ok)
        self.assertEqual(err, "ticket_invalid")

        # Wrong target, requester and transport
        ok, _, err = self.gateway.verify_offline(make_ticket("thing-secret", payload(target="workstation")))
        self.assertEqual(err, "wrong_target")
        ok, _, err = self.gateway.verify_offline(make_ticket("thing-secret", payload(requester="the-thing")))
        self.assertEqual(err, "wrong_requester")
        ok, _, err = self.gateway.verify_offline(make_ticket("thing-secret", payload(transport="webrtc")))
        self.assertEqual(err, "ticket_invalid")

        # Expired connect window
        stale = payload(connect_expires_at=time.time() - 1)
        ok, _, err = self.gateway.verify_offline(make_ticket("thing-secret", stale))
        self.assertEqual(err, "ticket_expired")

    def test_consume_is_single_use_and_audits(self):
        good = make_ticket("thing-secret", payload())
        first = self.gateway.validate_and_consume(good)
        self.assertTrue(first["ok"], first)
        self.assertEqual(first["session_id"], "sess-1")
        self.assertEqual(self.calls[-1][0], "/api/events/stream/consume")

        # Same ticket again is rejected locally without another connector call.
        before = len(self.calls)
        second = self.gateway.validate_and_consume(good)
        self.assertFalse(second["ok"])
        self.assertEqual(second["error"], "ticket_used")
        self.assertEqual(len(self.calls), before + 1)  # only the denied audit report

        # Connector rejection (e.g. stream_busy) fails closed.
        busy = make_ticket("thing-secret", payload(ticket_id="st-test-2", session_id="sess-2"))
        self.gateway._post = lambda path, data, timeout=3.0: {"ok": False, "error": "stream_busy", "status": 409}
        res = self.gateway.validate_and_consume(busy)
        self.assertFalse(res["ok"])
        self.assertEqual(res["error"], "stream_busy")

    def test_frame_queue_drops_oldest_and_close_reports_reason(self):
        async def run():
            viewer = FakeViewer()
            ticket = {"ticket_id": "st-1", "session_id": "s-1", "max_duration_sec": 1}
            self.assertTrue(await self.gateway.open_session(viewer, ticket))
            self.assertFalse(await self.gateway.open_session(FakeViewer(), ticket))  # single active viewer
            self.gateway.push_frame(b"\xff\xd8first")
            self.gateway.push_frame(b"\xff\xd8second")
            self.gateway.push_frame(b"\xff\xd8third")  # drops first
            queue = self.gateway._session["queue"]
            self.assertEqual(queue.qsize(), 2)
            self.assertEqual(queue.get_nowait(), b"\xff\xd8second")
            self.assertEqual(queue.get_nowait(), b"\xff\xd8third")
            await self.gateway.close_session("consent_required")
            self.assertTrue(viewer.closed is not None)
            paths = [c[0] for c in self.calls]
            self.assertIn("/api/events/stream/denied", paths)
            self.assertNotIn("/api/events/stream/stop", paths)
            self.assertFalse(self.gateway.is_active)

            # Nested close is a no-op; a normal stop reports stream/stop.
            viewer2 = FakeViewer()
            await self.gateway.open_session(viewer2, {"ticket_id": "st-2", "session_id": "s-2", "max_duration_sec": 5})
            sent_ok = await self.gateway.send_viewer_json({"type": "face_directory", "directory": {"profiles": []}})
            self.assertTrue(sent_ok)
            self.assertIn("face_directory", viewer2.sent[-1])
            await self.gateway.close_session("max_duration_reached")
            self.assertFalse(await self.gateway.send_viewer_json({"type": "face_directory"}))
            self.assertEqual(self.calls[-1][0], "/api/events/stream/stop")
            self.assertEqual(self.calls[-1][1]["reason"], "max_duration_reached")

        asyncio.run(run())


if __name__ == "__main__":
    unittest.main()
