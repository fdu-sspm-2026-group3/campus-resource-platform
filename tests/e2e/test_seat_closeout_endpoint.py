"""REQ-X-008: explicit consumer URL uses actual socket transport and strict evidence."""
import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import tempfile
import threading
import unittest
import uuid

from seat_closeout_runner import Runner
import seat_closeout_support as support
from test_seat_closeout_runner import Fixture


class ReqX008EndpointTests(unittest.TestCase):
    def http(self, urls):
        try:
            return support.Http(urls)
        except support.Failure as error:
            self.fail("Registered consumer endpoint rejected before HTTP: " + str(error))

    def test_req_x_008_v2_consumer_and_legacy_paths_use_exact_socket_headers(self):
        calls = []
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                calls.append((self.path, dict(self.headers)))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"roomId":7}')
            def log_message(self, *args):
                pass
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            base = "http://127.0.0.1:" + str(server.server_port)
            for prefix in ("/api/d/space/v1", "/api/d/space/v2/consumer"):
                with self.subTest(prefix=prefix):
                    api = self.http({"space": base + prefix})
                    trace = str(uuid.uuid4())
                    self.assertEqual(api.call("space", "/rooms/7", token="socket-user",
                                              trace=trace), {"roomId": 7})
                    path, headers = calls[-1]
                    self.assertEqual(path, prefix + "/rooms/7")
                    self.assertEqual(headers["Authorization"], "Bearer socket-user")
                    self.assertEqual(headers["X-Request-Id"], trace)
                    self.assertNotIn("X-Caller-Service", headers)
        finally:
            server.shutdown()
            server.server_close()
            thread.join()

    def test_req_x_008_consumer_allowlist_preserves_unsafe_and_cross_service_rejections(self):
        for service, url in (
            ("space", "https://test.example/api/d/space/v2"),
            ("space", "https://test.example/api/d/space/v2/consumer-extra"),
            ("space", "https://test.example/api/d/space/v2/consumer/rooms"),
            ("identity", "https://test.example/api/d/space/v2/consumer"),
            ("m1", "https://test.example/api/d/space/v2/consumer"),
            ("space", "http://test.example/api/d/space/v2/consumer"),
            ("space", "https://u:p@test.example/api/d/space/v2/consumer"),
            ("space", "https://test.example/api/d/space/v2/consumer?token=private"),
            ("space", "https://test.example/api/d/space/v2/consumer#private"),
        ):
            with self.subTest(service=service, url=url):
                with self.assertRaisesRegex(support.Failure, "UNSAFE_ENDPOINT"):
                    support.Http({service: url})

    def test_req_x_008_v2_full_socket_phases_keep_delivery_audit_and_restore(self):
        fixture = Fixture()
        original = fixture.respond
        def respond(method, target, headers, body):
            if target.startswith("/api/d/space/v1/"):
                return 410, {}
            return original(method, target, headers, body)
        fixture.respond = respond
        try:
            with tempfile.TemporaryDirectory() as folder:
                token = str(Path(folder) / "service-token")
                support.write_json(token, {"environment": "test", "service": "m1-seat",
                                          "accessToken": "service"})
                settings = {"roomId": 7, "m1TokenFile": token, "testConfigExclusive": True,
                    "auditResourceType": "SEAT_RESERVATION", "auditAction": "SEAT_RESERVATION_VIOLATED",
                    **{role: {"username": role, "password": "fixture"} for role in ("admin", "student", "other")}}
                urls = {name: "http://127.0.0.1:" + str(fixture.server.server_port) + prefix
                        for name, prefix in support.PREFIXES.items()}
                urls["space"] = "http://127.0.0.1:" + str(fixture.server.server_port) + "/api/d/space/v2/consumer"
                state = {"run": str(uuid.uuid4()), "plan": fixture.plan, "phase": "prepare",
                         "configs": {}, "operations": {}, "evidence": {}}
                runner = Runner(settings, state, lambda: None, self.http(urls),
                                now=lambda: fixture.now, poll_seconds=.01)
                runner.prepare()
                for phase, when in (("before", "before"), ("grace", "grace"), ("expire", "newExpiry")):
                    fixture.now = support.instant(fixture.plan[when]) + dt.timedelta(seconds=1)
                    getattr(runner, phase)()
                self.assertEqual(state["phase"], "complete")
                self.assertEqual(state["evidence"]["violated"]["status"], "SENT")
                self.assertEqual(state["evidence"]["audit"]["eventId"], "m1-seat:reservation:2:violated")
                space = [path for _, path, _, _ in fixture.calls if path.startswith("/api/d/space/")]
                self.assertEqual(space, ["/api/d/space/v2/consumer/rooms/7"])
                runner.restore()
                self.assertTrue(state["restored"])
                self.assertEqual(fixture.configs["m1.checkin.window-minutes"]["value"], 15)
        finally:
            fixture.close()


if __name__ == "__main__":
    unittest.main()
