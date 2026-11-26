"""REQ-M1-005 operator regression through real sockets and CLI subprocesses."""
import contextlib
import datetime as dt
import importlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import uuid
from unittest.mock import patch

from checkin_http_fixture import Fixture
from seat_closeout_support import Failure, Pending, instant, read_json, write_json


class ReqM1005HttpTools(unittest.TestCase):
    def setUp(self):
        self.flow = importlib.import_module("checkin_device_http")
        self.runner_module = importlib.import_module("checkin_device_runner")
        self.fixture = Fixture()
        self.addCleanup(self.fixture.close)
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        root = Path(self.folder.name)
        self.device = root / "device"
        self.device.write_text(self.fixture.old + "\n")
        self.device.chmod(0o600)
        self.settings = {"environment": "test", "testDeviceExclusive": True,
            "roomId": 7, "wrongRoomId": 8, "urls": self.fixture.urls,
            "deviceTokenFile": str(self.device), "timeFrom": "2026-11-25T14:00:00+08:00",
            "rolloverTimeFrom": "2026-11-26T00:00:00+08:00",
            **{role: {"username": role, "password": "private-password"} for role in ("student", "other")}}
        self.state_file = str(root / "state")
        self.settings_file = str(root / "settings")
        write_json(self.settings_file, self.settings)
        self.state = self.flow.new_state(self.settings, self.fixture.now)
        self.save = lambda: write_json(self.state_file, self.state)
        self.save()

    def runner(self):
        return self.runner_module.Runner(self.settings, self.state, self.save,
                                        now=lambda: self.fixture.now)

    def prepared(self):
        self.runner().prepare()
        self.fixture.now = instant(self.state["plan"]["timeFrom"]) + dt.timedelta(seconds=1)

    def checked(self):
        self.prepared()
        self.runner().checkin()

    def rotated(self):
        self.checked()
        self.device.write_text(self.fixture.new + "\n")
        self.fixture.active = self.fixture.new
        self.runner().rotate()

    def test_req_m1_005_real_login_owner_checkin_and_exact_receipt_replay(self):
        self.checked()
        rid = self.state["bookings"]["initial"]["reservationId"]
        self.assertEqual(self.fixture.bookings[rid]["status"], "CHECKED_IN")
        self.assertIn("checkin", self.state["evidence"])
        writes = [call for call in self.fixture.calls if call[1].endswith("/checkins")]
        student = [call for call in writes if call[2].get("Authorization") == "Bearer fixture.jwt.student"]
        successes = [call for call in student if call[3]["code"] == self.state["oldCode"]["code"]]
        self.assertGreaterEqual(len(successes), 3)
        self.assertEqual(successes[0][2]["Idempotency-Key"], successes[1][2]["Idempotency-Key"])
        self.assertEqual(successes[0][2]["X-Request-Id"], successes[1][2]["X-Request-Id"])
        self.assertNotEqual(successes[-1][2]["Idempotency-Key"], successes[0][2]["Idempotency-Key"])
        for _, path, headers, body in self.fixture.calls:
            if "/identity/" in path:
                self.assertNotIn(self.fixture.old, json.dumps([headers, body]))
        self.assertEqual(self.state["identities"], {"student": 91, "other": 92})

    def test_req_m1_005_old_device_rejected_after_explicit_rotation_and_revoke(self):
        self.rotated()
        self.assertIn("rotate", self.state["evidence"])
        self.assertEqual(self.state["evidence"]["rotate"]["dailyCodeChanged"], False)
        self.device.unlink()
        self.fixture.active = None
        self.runner().revoke()
        self.assertIn("revoke", self.state["evidence"])
        self.assertFalse(self.flow.complete(self.state))
        self.assertNotIn("rollover", self.state["evidence"])

    def test_req_m1_005_real_day_rollover_rejects_old_code_on_fresh_reservation(self):
        self.rotated()
        self.fixture.now = instant(self.state["plan"]["rolloverTimeFrom"]) + dt.timedelta(seconds=1)
        self.runner().rollover()
        self.assertIn("rollover", self.state["evidence"])
        daily = self.state["bookings"]["daily"]["reservationId"]
        self.assertNotEqual(daily, self.state["bookings"]["initial"]["reservationId"])
        self.assertEqual(self.fixture.bookings[daily]["status"], "CHECKED_IN")
        old_calls = [call for call in self.fixture.calls if call[1].endswith("/checkins")
                     and call[3] == {"reservationId": daily, "code": self.state["oldCode"]["code"]}]
        self.assertTrue(old_calls)
        self.fixture.active = None
        self.runner().revoke()
        self.assertTrue(self.flow.complete(self.state))
        self.runner().cleanup()
        self.assertTrue(all(row["status"] == "CANCELLED" for row in self.fixture.bookings.values()))

    def test_req_m1_005_time_gates_do_no_business_writes_and_never_claim_pass(self):
        self.runner().prepare()
        self.fixture.calls.clear()
        with self.assertRaises(Pending) as pending:
            self.runner().checkin()
        self.assertEqual(pending.exception.next_at, self.state["plan"]["timeFrom"])
        self.assertFalse(any(call[0] == "POST" for call in self.fixture.calls))
        self.prepared()
        self.runner().checkin()
        with self.assertRaises(Pending):
            self.runner().rollover()
        self.assertNotIn("rollover", self.state["evidence"])
        self.assertFalse(self.flow.complete(self.state))

    def test_req_m1_005_current_permission_identity_and_wrong_user_are_enforced(self):
        self.fixture.denied_permission = True
        with self.assertRaisesRegex(Failure, "CURRENT_SEAT_BOOK_REQUIRED"):
            self.runner().prepare()
        self.assertFalse(self.fixture.bookings)
        self.fixture.denied_permission = False
        self.prepared()
        self.fixture.changed_identity = True
        with self.assertRaisesRegex(Failure, "ACTOR_IDENTITY_CHANGED"):
            self.runner().checkin()
        self.fixture.changed_identity = False
        self.fixture.accept_wrong_user = True
        with self.assertRaises(Failure):
            self.runner().checkin()
        self.assertNotIn("checkin", self.state["evidence"])

    def test_req_m1_005_false_rotation_revocation_or_old_code_acceptance_cannot_pass(self):
        self.checked()
        self.device.write_text(self.fixture.new + "\n")
        with self.assertRaises(Failure):
            self.runner().rotate()
        self.assertNotIn("rotate", self.state["evidence"])
        self.fixture.active = self.fixture.new
        self.runner().rotate()
        with self.assertRaises(Failure):
            self.runner().revoke()
        self.assertNotIn("revoke", self.state["evidence"])
        self.fixture.now = instant(self.state["plan"]["rolloverTimeFrom"]) + dt.timedelta(seconds=1)
        self.fixture.reject_old = False
        with self.assertRaises(Failure):
            self.runner().rollover()
        self.assertNotIn("rollover", self.state["evidence"])

    def test_req_m1_005_lost_checkin_reply_keeps_original_key_and_first_timestamp(self):
        self.prepared()
        self.fixture.dropped = True
        self.runner().checkin()
        initial = self.state["evidence"]["checkin"]["checkedInAt"]
        self.fixture.now += dt.timedelta(seconds=1)
        self.runner().checkin()
        self.assertEqual(self.state["evidence"]["checkin"]["checkedInAt"], initial)
        self.assertEqual(len(self.fixture.bookings), 1)

    def test_req_m1_005_outage_no_pass_and_cleanup_replays_uncertain_creation(self):
        self.prepared()
        self.fixture.server_error = True
        with self.assertRaises(Failure):
            self.runner().checkin()
        self.assertNotIn("checkin", self.state["evidence"])
        self.assertEqual(self.fixture.bookings[1]["status"], "RESERVED")
        self.state["bookings"].clear()
        self.runner().cleanup()
        self.assertEqual(len(self.fixture.bookings), 1)
        self.assertEqual(self.fixture.bookings[1]["status"], "CANCELLED")
        self.assertFalse(self.flow.complete(self.state))

    def test_req_m1_005_invalid_device_file_or_code_shape_stops_before_checkin(self):
        self.device.chmod(0o644)
        with self.assertRaises(Failure):
            self.runner().prepare()
        self.assertFalse(self.fixture.bookings)
        self.device.chmod(0o600)
        self.fixture.bad_code_shape = True
        with self.assertRaises(Failure):
            self.runner().prepare()
        self.assertFalse(self.fixture.bookings)

    def test_req_m1_005_early_revoke_then_restored_device_requires_fresh_final_revoke(self):
        self.rotated()
        self.fixture.active = None
        self.runner().revoke()
        self.assertIn("revoke", self.state["evidence"])
        self.fixture.active = self.fixture.new
        self.fixture.now = instant(self.state["plan"]["rolloverTimeFrom"]) + dt.timedelta(seconds=1)
        self.runner().rollover()
        self.assertFalse(self.flow.complete(self.state))
        self.assertNotIn("revoke", self.state["evidence"])
        self.fixture.active = None
        self.runner().revoke()
        self.assertTrue(self.flow.complete(self.state))

    def test_req_m1_005_rollover_uncertain_reply_reuses_first_observed_new_day_code(self):
        self.rotated()
        self.fixture.now = instant(self.state["plan"]["rolloverTimeFrom"]) + dt.timedelta(seconds=1)
        self.fixture.server_error = True
        with self.assertRaises(Failure):
            self.runner().rollover()
        self.fixture.server_error = False
        self.runner().rollover()
        self.assertIn("rollover", self.state["evidence"])
        self.assertEqual(len(self.fixture.bookings), 2)

    def test_req_m1_005_late_rollover_cannot_create_backdated_business(self):
        self.rotated()
        self.fixture.now = instant(self.state["plan"]["rolloverTimeTo"]) + dt.timedelta(seconds=1)
        self.fixture.calls.clear()
        with self.assertRaisesRegex(Failure, "CHECKIN_OBSERVATION_WINDOW_MISSED"):
            self.runner().rollover()
        self.assertEqual(len(self.fixture.bookings), 1)
        self.assertFalse(any(call[1].endswith("/reservations") and call[0] == "POST"
                             for call in self.fixture.calls))

    def test_req_m1_005_changed_body_same_checkin_key_must_conflict(self):
        self.checked()
        changes = [call for call in self.fixture.calls if call[1].endswith("/checkins")
                   and call[3]["code"] == "invalid-checkin-code"
                   and call[2]["Authorization"] == "Bearer fixture.jwt.student"]
        self.assertEqual(len(changes), 1)
        self.assertEqual(changes[0][2]["Idempotency-Key"], self.state["operations"]["check:initial"]["key"])

    def test_req_m1_005_cli_pending_and_private_state_never_prints_credentials(self):
        self.fixture.now = dt.datetime.now(self.fixture.now.tzinfo)
        start = self.fixture.now.replace(minute=0, second=0, microsecond=0) + dt.timedelta(hours=2)
        self.settings["timeFrom"] = start.isoformat()
        self.settings.pop("rolloverTimeFrom")
        write_json(self.settings_file, self.settings)
        self.state = self.flow.new_state(self.settings, self.fixture.now)
        self.save()
        self.runner().prepare()
        calls_before_pending = len(self.fixture.calls)
        with patch.dict(os.environ, {"CHECKIN_HTTP_SETTINGS_FILE": self.settings_file,
                                    "CHECKIN_HTTP_STATE_FILE": self.state_file}):
            output = io.StringIO()
            with contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
                result = self.flow.main(["rollover"])
            self.assertEqual(result, 75)
            self.assertEqual(json.loads(output.getvalue())["status"], "PENDING")
            self.assertEqual(len(self.fixture.calls), calls_before_pending)
            for secret in (self.fixture.old, "private-password", self.state["oldCode"]["code"]):
                self.assertNotIn(secret, output.getvalue())
        self.assertEqual(Path(self.state_file).stat().st_mode & 0o777, 0o600)
        self.assertNotIn("fixture.jwt", Path(self.state_file).read_text())
        env = {**os.environ, "CHECKIN_HTTP_SETTINGS_FILE": self.settings_file,
               "CHECKIN_HTTP_STATE_FILE": self.state_file}
        self.settings["environment"] = "prod"
        write_json(self.settings_file, self.settings)
        result = subprocess.run([sys.executable, "-B", "tests/e2e/checkin_device_http.py", "prepare"],
            cwd=Path(__file__).resolve().parents[2], env=env, text=True, capture_output=True)
        self.assertEqual(result.returncode, 1)
        self.assertIn("ISOLATED_TEST_REQUIRED", result.stderr)
        self.assertNotIn("private-password", result.stderr)

    def test_req_m1_005_actual_cli_prepare_uses_real_now_and_public_socket_calls(self):
        self.fixture.now = dt.datetime.now(self.fixture.now.tzinfo)
        start = self.fixture.now.replace(minute=0, second=0, microsecond=0) + dt.timedelta(hours=1)
        if start - self.fixture.now < dt.timedelta(minutes=5):
            start += dt.timedelta(hours=1)
        self.settings["timeFrom"] = start.isoformat()
        self.settings.pop("rolloverTimeFrom")
        write_json(self.settings_file, self.settings)
        Path(self.state_file).unlink()
        env = {**os.environ, "CHECKIN_HTTP_SETTINGS_FILE": self.settings_file,
               "CHECKIN_HTTP_STATE_FILE": self.state_file}
        command = [sys.executable, "-B", "tests/e2e/checkin_device_http.py"]
        root = Path(__file__).resolve().parents[2]
        for phase in ("plan", "prepare", "prepare"):
            result = subprocess.run([*command, phase], cwd=root, env=env, text=True, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            for secret in (self.fixture.old, "private-password", "fixture.jwt.student"):
                self.assertNotIn(secret, result.stdout + result.stderr)
        saved = read_json(self.state_file)
        self.assertIn("prepared", saved["evidence"])
        self.assertEqual(len(self.fixture.bookings), 1)
        for method, _, headers, _ in self.fixture.calls:
            uuid.UUID(headers["X-Request-Id"])
            if method == "POST" and "Idempotency-Key" in headers:
                uuid.UUID(headers["Idempotency-Key"])
        result = subprocess.run([*command, "checkin"], cwd=root, env=env, text=True, capture_output=True)
        self.assertEqual(result.returncode, 75)
        self.assertEqual(json.loads(result.stdout)["status"], "PENDING")
        self.assertFalse(any(path.endswith("/checkins") for _, path, _, _ in self.fixture.calls))


if __name__ == "__main__":
    unittest.main()
