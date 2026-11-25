"""REQ-X-008 public preparation: actual socket, stable writes and private outputs."""
import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib
import json
from pathlib import Path
import tempfile
import threading
import unittest


class ReqX008PrepareTest(unittest.TestCase):
    def setUp(self):
        self.tool = importlib.import_module("seat_cloud_prepare")
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.calls, self.receipts, self.users = [], {}, {}
        self.sha = "2974bd26759aa78340a57bae6893d1ebed555d8c"
        self.wrong_sha, self.denied, self.fail_batch = False, False, False
        fixture = self
        class Handler(BaseHTTPRequestHandler):
            def respond(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"null")
                status, result = fixture.reply(self.command, self.path, dict(self.headers), body)
                self.send_response(status)
                self.end_headers()
                self.wfile.write(json.dumps(result).encode())
            do_GET = do_POST = respond
            def log_message(self, *args):
                pass
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever)
        self.thread.start()
        self.addCleanup(self.thread.join)
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        base = "http://127.0.0.1:" + str(self.server.server_port)
        self.source = {"environment": "test", "isolatedTest": True, "candidate": self.sha,
            "timeFrom": (dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).replace(
                minute=0, second=0, microsecond=0) + dt.timedelta(hours=2)).isoformat(),
            "origins": {s: base for s in ("identity", "space", "notify", "m1", "m2", "m3")},
            "existingDeviceHashes": {}}
        for role in ("admin", "student", "other"):
            path = self.root / role
            self.tool.write_json(path, {"username": role, "password": "private-password"})
            self.source[role + "File"] = str(path)
        path = self.root / "m1-token"
        self.tool.write_json(path, {"environment": "test", "service": "m1-seat", "accessToken": "service"})
        self.source["m1TokenFile"] = str(path)
        self.output = self.root / "output"

    def reply(self, method, path, headers, body):
        self.calls.append((method, path, headers, body))
        role = headers.get("Authorization", "").removeprefix("Bearer ")
        if path == "/actuator/info":
            return 200, {"git": {"commit": {"id": "0" * 40 if self.wrong_sha else self.sha}},
                         "build": {"version": "0.1.0-SNAPSHOT"}}
        if path.endswith("/auth/login"):
            return 200, {"accessToken": body["username"]}
        if path.endswith("/me"):
            if role in ("admin", "student", "other", "service"):
                return 200, {"id": {"admin": 11, "student": 12, "other": 13, "service": 14}[role],
                             "permissions": ["SEAT_BOOK"]}
            return 200, next(value for value in self.users.values() if value["username"] == role)
        if path.endswith("/authorize"):
            allowed = role == "admin" or (role == "service" and body["permission"] == "AUDIT_SUBMIT") or (
                role != "service" and body["permission"] == "SEAT_BOOK")
            return 200, {"allowed": allowed and not self.denied, "matchedRoles": []}
        if path.endswith("/admin/users/12"):
            return 200, {"id": 12, "roleIds": [4], "permissions": ["SEAT_BOOK"], "enabled": True}
        if "/admin/roles?" in path:
            return 200, {"items": [{"id": 4, "code": "STUDENT", "serviceOwned": False}], "total": 1}
        if path.endswith("/admin/users"):
            key = headers["Idempotency-Key"]
            if key not in self.receipts:
                self.receipts[key] = {"id": 20 + len(self.users), "username": body["username"],
                                     "permissions": ["SEAT_BOOK"], "roleIds": [4], "enabled": True}
                self.users[key] = self.receipts[key]
            return 201, self.receipts[key]
        if path.endswith("/consumer/rooms"):
            return 200, [{"roomId": 81, "active": True}]
        if path == "/api/d/space/v2/rooms":
            key = headers["Idempotency-Key"]
            self.receipts.setdefault(key, {**body, "roomId": 82, "active": True})
            return 201, self.receipts[key]
        if path.endswith("/seats:batch"):
            if self.fail_batch:
                return 503, {}
            key = headers["Idempotency-Key"]
            self.receipts.setdefault(key, [{**s, "seatId": 100 + n, "roomId": 82,
                "legacySeatNo": s["seatNo"], "active": True} for n, s in enumerate(body["seats"])])
            return 201, self.receipts[key]
        if path.endswith("/opening-rules"):
            room = next(r for r in self.receipts.values() if isinstance(r, dict) and r.get("roomId") == 82)
            return 200, {k: room[k] for k in ("weeklyOpenWindows", "openWindowExceptions")}
        if "/consumer/rooms/82" in path:
            return 200, {"roomId": 82, "active": True}
        raise AssertionError(path)

    def test_req_x_008_real_public_create_replay_and_no_shared_rule_write(self):
        self.tool.prepare(self.source, self.output)
        self.tool.prepare(self.source, self.output)
        seat = self.tool.read_json(self.output / "seat.settings")
        device = self.tool.read_json(self.output / "device.settings")
        self.assertEqual((seat["roomId"], device["roomId"]), (82, 82))
        self.assertNotEqual(seat["seatId"], device["seatId"])
        self.assertEqual(device["wrongRoomId"], 81)
        room = next(c[3] for c in self.calls if c[1] == "/api/d/space/v2/rooms")
        self.assertEqual((room["visibility"], room["roomType"], room["departmentId"]), ("CAMPUS", "GENERAL", None))
        self.assertEqual(len(room["weeklyOpenWindows"]), 7)
        self.assertEqual(room["weeklyOpenWindows"][0]["windows"], [{"from": "00:00", "to": "24:00"}])
        self.assertTrue(room["name"].startswith("test-M1-"))
        self.assertFalse(any(method in ("PUT", "DELETE") for method, *_ in self.calls))
        self.assertEqual(len(self.users), 2)
        self.assertEqual(len([r for r in self.receipts.values() if isinstance(r, list)]), 1)
        self.assertEqual((self.output / "seat.settings").stat().st_mode & 0o777, 0o600)

    def test_req_x_008_wrong_candidate_and_current_denial_stop_before_writes(self):
        for field in ("wrong_sha", "denied"):
            setattr(self, field, True)
            with self.assertRaises(self.tool.Failure):
                self.tool.prepare(self.source, self.output)
            self.assertFalse(any(c[1].endswith(("/admin/users", "/v2/rooms")) for c in self.calls))
            setattr(self, field, False)

    def test_req_x_008_uncertain_batch_resumes_original_key_without_duplicate_room(self):
        self.fail_batch = True
        with self.assertRaises(self.tool.Failure):
            self.tool.prepare(self.source, self.output)
        self.fail_batch = False
        self.tool.prepare(self.source, self.output)
        rows = [c for c in self.calls if c[1].endswith("/seats:batch")]
        self.assertEqual(len({c[2]["Idempotency-Key"] for c in rows}), 1)
        self.assertEqual(len([r for r in self.receipts.values() if isinstance(r, dict) and r.get("roomId")]), 1)


if __name__ == "__main__":
    unittest.main()
