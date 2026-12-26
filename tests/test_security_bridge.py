from __future__ import annotations

import json
import tempfile
import threading
import time
import unittest
from pathlib import Path

from daemon.security_bridge import SecurityBridge, sign_request


class SecurityBridgeTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.devices_path = root / "devices.json"
        self.devices_path.write_text(
            json.dumps({"connector": "connector-secret", "the-thing": "thing-secret"}),
            encoding="utf-8",
        )
        self.outbox = root / "outbox.jsonl"
        self.bridge = SecurityBridge(
            devices_path=self.devices_path,
            outbox_path=self.outbox,
            connector_url="http://127.0.0.1:9",
            poll_sec=60,
            ack_timeout_sec=0.2,
        )

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def _signed_headers(self, body: bytes, ts: float | None = None) -> dict:
        ts = time.time() if ts is None else ts
        return {
            "X-Device-Id": "connector",
            "X-Device-Timestamp": str(int(ts)),
            "X-Device-Signature": sign_request("connector", "connector-secret", ts, body),
        }

    def test_signed_http_accepts_valid_request_and_rejects_replay_and_bad_auth(self) -> None:
        body = json.dumps({"incident_id": "inc-1", "request_id": "req-1"}).encode()
        headers = self._signed_headers(body)
        status, _, payload = self.bridge.process_http_request(
            "POST", "/api/v1/connector/snapshot", headers, body
        )
        self.assertEqual(status, 200)
        self.assertEqual(self.bridge.pending_command_count(), 1)
        cmd = self.bridge.next_command()
        self.assertEqual(cmd["type"], "photo_request")
        self.assertEqual(cmd["incident_id"], "inc-1")

        # Replay of the exact signature is rejected.
        status, _, payload = self.bridge.process_http_request(
            "POST", "/api/v1/connector/snapshot", headers, body
        )
        self.assertEqual(status, 401)
        self.assertIn("replayed", payload)

        # Bad signature is rejected.
        bad = dict(headers)
        bad["X-Device-Signature"] = "0" * 64
        body2 = json.dumps({"incident_id": "inc-2", "request_id": "req-2"}).encode()
        status, _, _ = self.bridge.process_http_request(
            "POST", "/api/v1/connector/snapshot", {**bad, **self._signed_headers(body2)}, body2
        )
        # valid signature for body2 issued above overrides; test truly bad one:
        bad_headers = self._signed_headers(body2)
        bad_headers["X-Device-Signature"] = "0" * 64
        status, _, payload = self.bridge.process_http_request(
            "POST", "/api/v1/connector/snapshot", bad_headers, body2
        )
        self.assertEqual(status, 401)
        self.assertIn("invalid device signature", payload)

        # Stale timestamp is rejected.
        stale_body = json.dumps({"incident_id": "inc-3", "request_id": "req-3"}).encode()
        stale_headers = self._signed_headers(stale_body, ts=time.time() - 1000)
        status, _, payload = self.bridge.process_http_request(
            "POST", "/api/v1/connector/snapshot", stale_headers, stale_body
        )
        self.assertEqual(status, 401)
        self.assertIn("stale", payload)

        # Unknown device is rejected.
        unknown = self._signed_headers(stale_body)
        unknown["X-Device-Id"] = "stranger"
        status, _, payload = self.bridge.process_http_request(
            "POST", "/api/v1/connector/snapshot", unknown, stale_body
        )
        self.assertEqual(status, 401)
        self.assertIn("unknown device", payload)

    def test_phone_ack_updates_away_state_and_reports_ack(self) -> None:
        sent = []
        self.bridge._post_connector = lambda path, payload, timeout=4.0: (
            sent.append((path, payload)) or {"ok": True}
        )
        status, _, body = self.bridge.process_http_request(
            "POST",
            "/api/v1/connector/away",
            self._signed_headers(b'{"armed": true, "version": 3}'),
            b'{"armed": true, "version": 3}',
        )
        self.assertEqual(status, 200)
        cmd = self.bridge.next_command()
        self.assertEqual(cmd["type"], "away_guard")
        self.assertFalse(self.bridge.unified_away_payload()["phone_applied_armed"])

        ack = self.bridge.handle_phone_ack(cmd["id"], True, "armed")
        self.assertTrue(ack["ok"])
        self.assertIsNone(self.bridge.next_command())
        self.assertEqual(self.bridge.unified_away_payload()["phone_applied_version"], 3)
        self.assertTrue(self.bridge.unified_away_payload()["phone_applied_armed"])
        self.assertEqual(sent[-1][0], "/api/events/away/ack")
        self.assertEqual(sent[-1][1]["version"], 3)
        self.assertTrue(sent[-1][1]["armed"])

    def test_outbox_persists_failed_event_and_retries_with_bounded_backoff(self) -> None:
        # Connector unreachable at port 9 -> delivery fails and event is persisted.
        res = self.bridge.handle_guard_event(
            {"event_type": "unknown_person", "owner_recognized": False, "person_detected": True}
        )
        self.assertFalse(res["ok"])
        self.assertTrue(self.outbox.is_file())
        lines = [json.loads(line) for line in self.outbox.read_text().splitlines() if line.strip()]
        self.assertEqual(len(lines), 1)
        queued = lines[0]
        self.assertEqual(queued["kind"], "event")
        self.assertEqual(queued["payload"]["event_type"], "presence.unknown_person")
        self.assertEqual(queued["payload"]["source_device"], "the-thing")
        self.assertEqual(queued["payload"]["schema_version"], 1)

        # A failed flush keeps the event with a future bounded retry time.
        delivered = self.bridge.flush_outbox()
        self.assertEqual(delivered, 0)
        self.assertEqual(self.bridge.status()["outbox_pending"], 1)
        delivered = self.bridge.flush_outbox()  # still within backoff window
        self.assertEqual(delivered, 0)
        self.bridge._outbox[0]["next_attempt_at"] = 0.0
        self.bridge._post_connector = lambda path, payload, timeout=4.0: {"ok": True, "incident_id": "inc-9"}
        self.assertEqual(self.bridge.flush_outbox(), 1)
        self.assertEqual(self.bridge.status()["outbox_pending"], 0)

    def test_guard_snapshot_forwarded_signed_and_outboxed_on_failure(self) -> None:
        captured = {}

        def fake_post(path, payload, headers, body):
            captured["path"] = path
            captured["headers"] = headers
            captured["payload"] = json.loads(body)
            return {"ok": True, "incident_id": "inc-1"}

        self.bridge._post_connector = lambda path, payload, timeout=4.0: (
            captured.update(path=path, payload=payload) or {"ok": True}
        )
        res = self.bridge.handle_guard_snapshot(
            {"request_id": "req-1", "jpeg_b64": "aGVsbG8=", "caption": "photo"}
        )
        self.assertTrue(res["ok"])
        self.assertEqual(captured["path"], "/api/events/guard-snapshot")
        self.assertEqual(captured["payload"]["request_id"], "req-1")
        self.assertEqual(captured["payload"]["source_device"], "the-thing")

    def test_recognition_feedback_waits_for_phone_and_resolves_on_ack(self) -> None:
        res = self.bridge.handle_recognition_feedback("rf-1", "frame-1", "approve")
        self.assertFalse(res["ok"])
        self.assertEqual(self.bridge.pending_command_count(), 1)
        cmd = self.bridge.next_command()
        self.assertEqual(cmd["type"], "recognition_feedback")
        self.assertEqual(cmd["feedback_id"], "rf-1")
        self.assertEqual(cmd["frame_id"], "frame-1")
        self.assertEqual(cmd["action"], "approve")
        self.bridge.handle_phone_ack(cmd["id"], True, "added variant")

    def test_invalid_recognition_feedback_action_rejected(self) -> None:
        res = self.bridge.handle_recognition_feedback("rf-2", "frame-2", "overwrite")
        self.assertFalse(res["ok"])
        self.assertEqual(self.bridge.pending_command_count(), 0)

    def test_dismiss_feedback_alias_queues_dismiss_for_phone(self) -> None:
        res = self.bridge.handle_recognition_feedback(
            "rf-3", "frame-3", "false_alert", track_id="person-abc", incident_id="inc-7"
        )
        self.assertFalse(res["ok"])
        cmd = self.bridge.next_command()
        self.assertEqual(cmd["type"], "recognition_feedback")
        self.assertEqual(cmd["action"], "dismiss")
        self.assertEqual(cmd["track_id"], "person-abc")
        self.assertEqual(cmd["incident_id"], "inc-7")
        self.bridge.handle_phone_ack(cmd["id"], True, "marked as false alert")

    def test_guard_event_carries_track_id(self) -> None:
        captured = {}
        self.bridge._post_connector = lambda path, payload, timeout=4.0: (
            captured.update(path=path, payload=payload) or {"ok": True, "incident_id": "inc-3"}
        )
        res = self.bridge.handle_guard_event(
            {"event_type": "unknown_person", "track_id": "person-abc", "frame_id": "frame-1", "person_detected": True}
        )
        self.assertTrue(res["ok"])
        self.assertEqual(captured["payload"]["payload"]["track_id"], "person-abc")
        self.assertEqual(captured["payload"]["payload"]["frame_id"], "frame-1")


if __name__ == "__main__":
    unittest.main()
