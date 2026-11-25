"""REQ-X-013/REQ-D-005: RFC3339 fractions survive real HTTP on cloud Python 3.10."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts/contracts"))
from validation import valid_format


class DateTimeRuntimeTest(unittest.TestCase):
    def test_req_d_005_date_time_all_fraction_precisions_are_valid(self):
        for fraction in ("", ".1", ".12", ".123", ".1234", ".62992", ".123456",
                         ".1234567", ".123456789", ".123456789012"):
            for zone in ("Z", "+08:00", "-03:30"):
                value = "2026-11-25T21:04:23" + fraction + zone
                with self.subTest(value=value):
                    self.assertTrue(valid_format(value, "date-time"))

    def test_req_x_013_invalid_date_time_still_fails(self):
        for value in ("2026-11-25 21:04:23+08:00", "2026-11-25T21:04:23",
                      "2026-02-29T21:04:23.12345Z", "2026-11-25T24:00:00Z",
                      "2026-11-25T21:60:23Z", "2026-11-25T21:04:23.Z",
                      "2026-11-25T21:04:23,12345Z", "2026-11-25T21:04:23+24:00",
                      "2026-11-25T21:04:23+08:00garbage"):
            with self.subTest(value=value):
                self.assertFalse(valid_format(value, "date-time"))

    def test_req_d_005_real_http_five_fraction_digits_validate_actual_config_contract(self):
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_GET(self):
                self.server.requests.append(self.path)
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps(self.server.body).encode())

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server.requests = []
        server.body = {"items": [{
            "key": "m1.booking.max-hours", "value": 4, "version": 1,
            "updatedAt": "2026-11-25T21:04:23.62992+08:00", "updatedBy": None}]}
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with tempfile.TemporaryDirectory() as value:
                folder = Path(value)
                folder.chmod(0o700)
                plan = folder / "plan.json"
                plan.write_text(json.dumps({"version": 1, "cases": [{
                    "id": "pg-five-digit-config-list",
                    "contract": str(ROOT / "contracts/d-identity.v1.yaml"),
                    "path": "/configs", "method": "GET", "expectStatus": [200],
                    "baseUrl": "http://127.0.0.1:" + str(server.server_port) + "/api/d/identity/v1"}]}))
                plan.chmod(0o600)
                env = {**os.environ, "CONTRACT_SCHEMA_RUNTIME_PLAN": str(plan)}
                env.pop("CONTRACT_SCHEMA_REQUIRE_BODY_COVERAGE", None)
                result = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/contracts/check.py"),
                                         "runtime"], env=env, capture_output=True, text=True)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                report = json.loads(result.stdout)
                self.assertEqual(1, report["successBodies"])
                self.assertEqual([], report["cases"][0]["errors"])
                self.assertNotIn(server.body["items"][0]["updatedAt"], result.stdout)
                self.assertEqual(["/api/d/identity/v1/configs"], server.requests)
        finally:
            server.shutdown()
            server.server_close()
            thread.join()


if __name__ == "__main__":
    unittest.main()
