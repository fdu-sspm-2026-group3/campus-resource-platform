"""REQ-X-011 script tests: real loopback HTTP; no service acceptance claim."""
from contextlib import contextmanager
import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
import urllib.parse
import urllib.request
import uuid

from workflow_http import Workflow


@contextmanager
def http_fixture(dispatch):
    requests = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            self.respond()

        def do_POST(self):
            self.respond()

        def do_PUT(self):
            self.respond()

        def respond(self):
            raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            request = {"method": self.command, "path": self.path,
                       "headers": dict(self.headers), "body": json.loads(raw) if raw else None}
            requests.append(request)
            status, body = dispatch(request)
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(body).encode())

        def log_message(self, *_):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    open_request = urllib.request.OpenerDirector.open

    def fixture_only(opener, request, *args, **kwargs):
        if urllib.parse.urlsplit(request.full_url).port != server.server_port:
            raise AssertionError("Script ignored configured E2E endpoint")
        return open_request(opener, request, *args, **kwargs)

    try:
        with patch("urllib.request.OpenerDirector.open", new=fixture_only):
            yield f"http://127.0.0.1:{server.server_port}", requests
    finally:
        server.shutdown()
        server.server_close()
        thread.join()


def configured(origin):
    workflow = Workflow.__new__(Workflow)
    workflow.settings = {"baseUrls": {service: origin + "/api/" + service + "/v1"
                                     for service in ("identity", "m1", "m2", "notify", "space", "m3")},
                         "waitSeconds": 1, "pollSeconds": .01}
    workflow.actors = {role: role + "-fixture" for role in ("admin", "student", "maintainer", "m2", "m3")}
    workflow.ids = {"admin": 10, "student": 11, "maintainer": 12}
    workflow.room = 7
    return workflow


class ApprovalScriptTests(unittest.TestCase):
    def test_req_x_011_configured_endpoint_and_write_identity(self):
        with http_fixture(lambda _: (200, {"ok": True})) as (origin, requests):
            workflow = configured(origin)
            self.assertEqual({"ok": True}, workflow.call(
                "m1", "/room-blocks:claim", role="m2", method="POST", body={"sourceRef": "101"}, key="claim-101"))
            request = requests[0]
            self.assertEqual("/api/m1/v1/room-blocks:claim", request["path"])
            self.assertEqual("Bearer m2-fixture", request["headers"]["Authorization"])
            self.assertEqual("m2-room", request["headers"]["X-Caller-Service"])
            self.assertEqual("claim-101", request["headers"]["Idempotency-Key"])
            self.assertEqual(str(uuid.UUID(request["headers"]["X-Request-Id"])), request["headers"]["X-Request-Id"])

    def test_req_x_011_endpoint_rejects_embedded_credentials(self):
        workflow = configured("https://secret-user:secret-password@example.invalid")
        with patch("urllib.request.urlopen", side_effect=AssertionError("Unsafe endpoint reached HTTP")):
            with self.assertRaisesRegex(AssertionError, "^Unsafe E2E endpoint$"):
                workflow.call("identity", "/me", role="student")

    def test_req_m2_003_real_approvers_self_authorization(self):
        def dispatch(request):
            role = request["headers"].get("Authorization", "").replace("Bearer ", "").replace("-token", "")
            if request["path"].endswith("/auth/login"):
                return 200, {"accessToken": request["body"]["username"] + "-token"}
            if request["path"].endswith("/me"):
                return 200, {"id": {"approver1": 20, "approver2": 21}[role]}
            body = request["body"]
            return 200, {"allowed": body["permission"] == "ROOM_BOOKING_APPROVE",
                         "reason": "TEST_FIXTURE", "matchedRoles": []}

        with http_fixture(dispatch) as (origin, requests):
            workflow = configured(origin)
            workflow.settings.update({role: {"username": role, "password": "fixture-password"}
                                      for role in ("approver1", "approver2")})
            workflow.load_approvers()
            self.assertEqual(20, workflow.ids["approver1"])
            self.assertEqual(21, workflow.ids["approver2"])
            auth = [r for r in requests if r["path"].endswith("/authorize")]
            self.assertEqual([20, 20, 21, 21], [r["body"]["subjectId"] for r in auth])
            self.assertEqual([{"roomId": 7}] * 4, [r["body"]["resource"] for r in auth])
            self.assertEqual(["Bearer approver1-token"] * 2 + ["Bearer approver2-token"] * 2,
                             [r["headers"]["Authorization"] for r in auth])

    def test_req_m2_003_approver_online_denial_fails_preflight(self):
        def dispatch(request):
            if request["path"].endswith("/auth/login"):
                return 200, {"accessToken": "approver-token"}
            if request["path"].endswith("/me"):
                return 200, {"id": 20}
            return 200, {"allowed": False, "reason": "ROLE_MISSING", "matchedRoles": []}

        with http_fixture(dispatch) as (origin, _):
            workflow = configured(origin)
            workflow.settings["approver1"] = {"username": "fixture", "password": "fixture"}
            with self.assertRaisesRegex(AssertionError, "Current ROOM_BOOKING_APPROVE required"):
                workflow.load_approvers()

    def test_req_m2_007_approved_cancel_runs_chain_before_release(self):
        def dispatch(request):
            if request["path"].endswith(":cancel"):
                return 200, {"status": "CANCEL_PENDING_L1", "currentLevel": 1}
            if request["path"].endswith(":approve"):
                return 200, {"status": "CANCELLED", "syncStatus": "SYNCED"}
            if "/room-blocks?" in request["path"]:
                return 200, {"items": [{"source": "M2_APPROVAL", "sourceRef": "101",
                                       "status": "RELEASED" if any(
                                           r["path"].endswith(":approve") for r in requests) else "ACTIVE"}]}
            return 200, {"status": "CANCELLED", "syncStatus": "SYNCED"}

        with http_fixture(dispatch) as (origin, requests):
            workflow = configured(origin)
            workflow.cancel_approved(101, ("admin",))
            actions = [r for r in requests if r["method"] == "POST"]
            self.assertEqual([":cancel", ":approve"], [r["path"][r["path"].index(":"):] for r in actions])
            self.assertTrue(all(r["headers"]["Idempotency-Key"] for r in actions))


if __name__ == "__main__":
    unittest.main()
