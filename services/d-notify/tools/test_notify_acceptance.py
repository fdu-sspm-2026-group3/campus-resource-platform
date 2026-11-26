"""Real TCP acceptance fixture; the CLI, journal and transport stay unmodified."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = Path(__file__).resolve().parents[3]
CLI = Path(__file__).with_name("notify_acceptance.py")
COMMIT = "a" * 40


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.respond("GET")

    def do_POST(self):
        self.respond("POST")

    def do_PUT(self):
        self.respond("PUT")

    def respond(self, method):
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        body = json.loads(raw) if raw else None
        status, response = self.server.fixture.call(method, self.path, dict(self.headers), body)
        encoded = json.dumps(response).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(encoded)

    def log_message(self, *_):
        pass


class Fixture:
    def __init__(self):
        self.calls, self.messages, self.receipts = [], {}, {}
        self.preferences = {12: ["EMAIL", "LOG"], 13: []}
        self.read_at = None
        self.allowed, self.commit, self.fail_once = True, COMMIT, False
        self.fail_restore, self.restore_failed, self.attempt_success = False, False, True
        self.restore_snapshot = []
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.fixture = self
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def call(self, method, path, headers, body):
        self.calls.append((method, path, headers, body))
        auth = headers.get("Authorization")
        user = {"Bearer e30.e30.student": 12, "Bearer e30.e30.other": 13,
                "Bearer e30.e30.service": 71}.get(auth)
        if path == "/actuator/info":
            return 200, {"service": "d-notify", "git": {"commit": {"id": self.commit}}}
        if path.endswith("/me"):
            return 200, {"id": user, "permissions": ["AUDIT_SUBMIT"] if user == 71 else []}
        if path.endswith("/authorize"):
            return 200, {"allowed": self.allowed, "reason": "TEST", "matchedRoles": []}
        tail = path.removeprefix("/api/d/notify/v1")
        if tail.startswith("/templates/"):
            return 200, {"code": "SEAT_REMIND_BEFORE", "name": "测试", "subject": "${roomName}",
                         "body": "${seatNo} ${timeFrom} ${timeTo}", "enabled": True,
                         "variables": ["roomName", "seatNo", "timeFrom", "timeTo"]}
        if tail.startswith("/preferences"):
            if user == 71:
                return self.error(403, "FORBIDDEN_MISSING_PERMISSION")
            if method == "GET":
                return 200, {"channels": self.preferences[user]}
            if self.fail_once:
                self.fail_once = False
                return self.error(400, "INVALID_ARGUMENT")
            if self.fail_restore and body["channels"] == ["EMAIL", "LOG"]:
                self.fail_restore = False
                self.restore_failed = True
                self.restore_snapshot = list(self.calls)
                return self.error(400, "INVALID_ARGUMENT")
            key = (user, headers["Idempotency-Key"])
            if key in self.receipts:
                if self.receipts[key] != body["channels"]:
                    return self.error(409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY")
            else:
                self.receipts[key] = body["channels"]
                self.preferences[user] = body["channels"]
            return 200, {"channels": self.receipts[key]}
        if tail == "/messages" and method == "POST":
            if user != 71:
                return self.error(403, "FORBIDDEN_MISSING_PERMISSION")
            key = body["bizKey"]
            exists = key in self.messages
            if not exists:
                self.messages[key] = {"messageId": "ntf_test", "bizKey": key,
                    "templateCode": body["templateCode"], "status": "SENT", "channel": "LOG",
                    "recipients": body["recipients"], "subject": body["variables"]["roomName"],
                    "body": " ".join(body["variables"].values()), "attemptCount": 0,
                    "createdAt": "2026-11-25T12:00:00Z", "sentAt": "2026-11-25T12:00:00Z"}
            return 200 if exists else 202, self.messages[key]
        if tail.startswith("/messages/") and tail.endswith("/attempts"):
            return 200, [{"sequence": 1, "channel": "LOG", "success": self.attempt_success, "error": None,
                          "attemptedAt": "2026-11-25T12:00:00Z"}]
        if tail.startswith("/messages/"):
            if user == 13:
                return self.error(403, "FORBIDDEN_MISSING_PERMISSION")
            return 200, next(iter(self.messages.values()))
        if tail.startswith("/inbox/"):
            if user != 12:
                return self.error(404, "RESOURCE_NOT_FOUND")
            self.read_at = self.read_at or "2026-11-25T12:01:00Z"
            return 200, {"messageId": "ntf_test", "readAt": self.read_at}
        if tail.startswith("/inbox"):
            if user == 71:
                return self.error(403, "FORBIDDEN_MISSING_PERMISSION")
            rows = [] if user != 12 else [{"messageId": row["messageId"], "subject": row["subject"],
                "body": row["body"], "status": row["status"], "channel": row["channel"],
                "createdAt": row["createdAt"], "readAt": self.read_at} for row in self.messages.values()]
            if "unreadOnly=true" in tail and self.read_at:
                rows = []
            return 200, {"items": rows, "total": len(rows), "unreadCount": 0 if self.read_at else len(rows),
                         "page": 0, "size": 100}
        return self.error(404, "RESOURCE_NOT_FOUND")

    @staticmethod
    def error(status, code):
        return status, {"code": code, "message": "测试", "details": {}}


class NotifyAcceptanceTest(unittest.TestCase):
    def setUp(self):
        self.http = Fixture()
        self.temp = tempfile.TemporaryDirectory()
        self.folder = Path(self.temp.name).resolve()
        self.folder.chmod(0o700)
        self.settings = {"version": 1, "environment": "test", "testAccountsOnly": True,
                         "testPreferencesExclusive": True, "expectedCommit": COMMIT,
                         "urls": {name: f"http://127.0.0.1:{self.http.server.server_port}{prefix}"
                                  for name, prefix in {"identity": "/api/d/identity/v1",
                                                       "notify": "/api/d/notify/v1"}.items()},
                         "student": {"userId": 12, "headersFile": str(self.folder / "student.json")},
                         "other": {"userId": 13, "headersFile": str(self.folder / "other.json")},
                         "serviceTokenFile": str(self.folder / "service.json")}
        for role in ("student", "other"):
            self.write(role + ".json", {"Authorization": "Bearer e30.e30." + role})
        self.write("service.json", {"environment": "test", "service": "m1-seat", "id": 71,
                                    "accessToken": "e30.e30.service"})
        self.state = self.folder / "state.json"

    def tearDown(self):
        self.http.close()
        self.temp.cleanup()

    def write(self, name, value):
        path = self.folder / name
        path.write_text(json.dumps(value))
        path.chmod(0o600)
        return path

    def run_cli(self, phase="run", expected=0):
        settings = self.write("settings.json", self.settings)
        result = subprocess.run([sys.executable, str(CLI), phase], cwd=ROOT,
            env={**os.environ, "NOTIFY_ACCEPTANCE_SETTINGS_FILE": str(settings),
                 "NOTIFY_ACCEPTANCE_STATE_FILE": str(self.state)}, capture_output=True, text=True)
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        self.assertNotIn("e30.", result.stdout + result.stderr)
        self.assertNotIn("Traceback", result.stdout + result.stderr)
        return result

    def test_req_d_013_real_http_inbox_read_preferences_restore_and_no_external_addresses(self):
        self.run_cli()
        self.assertEqual(self.http.preferences, {12: ["EMAIL", "LOG"], 13: []})
        self.assertEqual(len(self.http.messages), 1)
        self.assertIsNotNone(self.http.read_at)
        for method, path, _, body in self.http.calls:
            if method == "POST" and path.endswith("/messages"):
                self.assertEqual(body["channel"], "LOG")
                self.assertEqual(body["recipients"], [{"userId": 12}])
                self.assertNotIn("scheduledAt", body)
        self.run_cli()
        self.assertEqual(len(self.http.messages), 1)
        state = json.loads(self.state.read_text())
        self.assertEqual(state["phase"], "complete")
        self.assertEqual(state["preferences"]["original"], ["EMAIL", "LOG"])
        self.assertNotIn("Authorization", self.state.read_text())

    def test_req_d_013_revoked_service_or_wrong_version_prevents_notify_writes(self):
        self.http.allowed = False
        self.run_cli(expected=1)
        self.assertFalse(any(method != "GET" and "/notify/" in path for method, path, _, _ in self.http.calls))
        self.http.allowed = True
        self.http.commit = "b" * 40
        self.run_cli(expected=1)
        self.assertFalse(self.http.messages)

    def test_req_d_013_failed_preference_is_resumable_and_reuses_original_message(self):
        self.http.fail_once = True
        self.run_cli(expected=1)
        self.assertEqual(len(self.http.messages), 1)
        self.run_cli()
        self.assertEqual(len(self.http.messages), 1)
        self.assertEqual(self.http.preferences[12], ["EMAIL", "LOG"])

    def test_req_d_013_restore_does_not_overwrite_external_preference_change(self):
        self.http.fail_once = True
        self.run_cli(expected=1)
        self.http.preferences[12] = ["EMAIL"]
        self.run_cli("restore", expected=1)
        self.assertEqual(self.http.preferences[12], ["EMAIL"])

    def test_req_d_013_resume_restore_does_not_repeat_acceptance_writes(self):
        self.http.fail_restore = True
        self.run_cli(expected=1)
        self.assertTrue(self.http.restore_failed)
        before = len(self.http.calls)
        self.run_cli()
        resumed = self.http.calls[before:]
        self.assertFalse(any(method == "POST" and path.endswith("/messages")
                             for method, path, _, _ in resumed))
        self.assertEqual(self.http.preferences[12], ["EMAIL", "LOG"])

    def test_req_d_013_failed_log_attempt_cannot_be_reported_as_delivered(self):
        self.http.attempt_success = False
        self.run_cli(expected=1)

    def test_req_d_013_symlink_or_hardlink_credentials_reject_before_http(self):
        source = self.folder / "student.json"
        alias = self.folder / "alias.json"
        alias.symlink_to(source)
        self.settings["student"]["headersFile"] = str(alias)
        self.run_cli(expected=1)
        self.assertEqual(self.http.calls, [])
        alias.unlink()
        os.link(source, alias)
        self.run_cli(expected=1)
        self.assertEqual(self.http.calls, [])

    def test_req_d_013_prod_unacknowledged_accounts_and_symlink_settings_reject_before_http(self):
        self.settings["environment"] = "prod"
        self.run_cli(expected=1)
        self.assertEqual(self.http.calls, [])
        self.settings["environment"] = "test"
        self.settings["testAccountsOnly"] = False
        self.run_cli(expected=1)
        self.assertEqual(self.http.calls, [])


if __name__ == "__main__":
    unittest.main()
