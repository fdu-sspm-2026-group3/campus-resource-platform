"""REQ-X-013: a real socket serves bodies; production validation and transport run unchanged."""
import copy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
import yaml
from test_diff import ROOT, CLI, contract


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.server.received.append((self.path, self.headers.get("Authorization")))
        self.send_response(self.server.status)
        self.send_header("Content-Type", self.server.media)
        self.end_headers()
        self.wfile.write(self.server.body)

    def do_POST(self):
        self.server.received.append((self.path, self.headers.get("Idempotency-Key")))
        self.send_response(201)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(self.server.body)

    def log_message(self, *_):
        pass


class RuntimeTest(unittest.TestCase):
    def setUp(self):
        self.http = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.http.status, self.http.media = 201, "application/json"
        self.http.body = json.dumps({"id": 4, "status": "A", "note": None}).encode()
        self.http.received = []
        self.thread = threading.Thread(target=self.http.serve_forever, daemon=True)
        self.thread.start()
        self.temp = tempfile.TemporaryDirectory()
        self.folder = Path(self.temp.name)
        self.spec = contract()
        self.spec["paths"]["/items"]["get"] = copy.deepcopy(self.spec["paths"]["/items"]["post"])
        self.spec["paths"]["/items"]["get"].pop("requestBody")
        self.case = {"id": "read-item", "contract": str(self.folder / "contract.yaml"),
                     "path": "/items", "method": "GET",
                     "baseUrl": f"http://127.0.0.1:{self.http.server_port}",
                     "expectStatus": [201]}

    def tearDown(self):
        self.http.shutdown()
        self.http.server_close()
        self.thread.join()
        self.temp.cleanup()

    def run_plan(self, expected, cases=None):
        (self.folder / "contract.yaml").write_text(yaml.safe_dump(self.spec))
        plan = self.folder / "plan.json"
        plan.write_text(json.dumps({"version": 1, "cases": [self.case] if cases is None else cases}))
        plan.chmod(0o600)
        result = subprocess.run([sys.executable, "-B", str(CLI), "runtime"],
                                env={**os.environ, "CONTRACT_SCHEMA_RUNTIME_PLAN": str(plan)},
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
        self.assertNotIn("Traceback", result.stderr)
        return json.loads(result.stdout)

    def test_req_x_013_http_success_body_required_type_enum_null_and_extra_fields(self):
        result = self.run_plan(0)
        self.assertEqual(result["successBodies"], 1)
        self.assertEqual(result["errorBodies"], 0)
        for body in ({"id": True, "status": "A"}, {"id": 4}, {"id": 4, "status": "BAD"},
                     {"id": 4, "status": "A", "note": 8}):
            self.http.body = json.dumps(body).encode()
            self.assertTrue(self.run_plan(1)["cases"][0]["errors"])

    def test_req_x_013_error_body_validated_without_counting_business_success(self):
        self.http.status = 400
        self.case["expectStatus"] = [400]
        self.http.body = b'{"code":"INVALID_ARGUMENT"}'
        result = self.run_plan(0)
        self.assertEqual(result["successBodies"], 0)
        self.assertEqual(result["errorBodies"], 1)
        self.http.body = b'{"message":"missing code"}'
        self.assertTrue(self.run_plan(1)["cases"][0]["errors"])

    def test_req_x_013_unexpected_undeclared_status_and_non_json_cannot_pass(self):
        self.http.status = 202
        self.case["expectStatus"] = [202]
        self.assertTrue(self.run_plan(1)["cases"][0]["errors"])
        self.http.status = 201
        self.case["expectStatus"] = [201]
        self.http.media = "text/html"
        self.http.body = b"<html>not JSON</html>"
        self.assertTrue(self.run_plan(1)["cases"][0]["errors"])
        self.http.media = "application/json"
        self.http.body = b'{"id":NaN,"status":"A"}'
        self.assertTrue(self.run_plan(1)["cases"][0]["errors"])

    def test_req_x_013_unknown_keyword_and_empty_plan_are_unverified(self):
        self.spec["components"]["schemas"]["Item"]["unevaluatedProperties"] = False
        self.assertTrue(self.run_plan(2)["cases"][0]["unsupported"])
        self.assertEqual(self.run_plan(2, [])["error"], "EMPTY_RUNTIME_PLAN")

    def test_req_x_013_allof_anyof_oneof_if_not_additional_and_formats_are_real_constraints(self):
        self.spec["components"]["schemas"]["Item"] = {
            "allOf": [{"type": "object", "required": ["stamp", "status", "value"], "properties": {
                "stamp": {"type": "string", "format": "date-time"},
                "status": {"enum": ["A", "B"]},
                "value": {"anyOf": [{"type": "integer", "minimum": 1}, {"type": "null"}]}},
                "not": {"required": ["secret"]}},
                {"if": {"properties": {"status": {"const": "A"}}},
                 "then": {"properties": {"value": {"oneOf": [{"type": "integer"}, {"type": "string"}]}}}}]}
        self.http.body = b'{"stamp":"2026-11-25T08:00:00+08:00","status":"B","value":null}'
        self.run_plan(0)
        for body in ({"stamp": "2026-11-25T08:00:00", "status": "B", "value": None},
                     {"stamp": "2026-11-25T08:00:00Z", "status": "A", "value": None},
                     {"stamp": "2026-11-25T08:00:00Z", "status": "B", "value": 0},
                     {"stamp": "2026-11-25T08:00:00Z", "status": "B", "value": None, "secret": "marker"}):
            self.http.body = json.dumps(body).encode()
            self.run_plan(1)
        self.spec["components"]["schemas"]["Item"] = {"type": "object", "additionalProperties": {"type": "string"}}
        self.http.body = b'{"arbitrary":12}'
        self.run_plan(1)

    def test_req_x_013_no_response_values_or_credentials_in_diagnostics(self):
        secret = "private-runtime-marker"
        headers = self.folder / "headers.json"
        headers.write_text(json.dumps({"Authorization": "Bearer " + secret}))
        headers.chmod(0o600)
        self.case["headersFile"] = str(headers)
        self.http.body = json.dumps({"id": secret, "status": "BAD"}).encode()
        result = self.run_plan(1)
        self.assertNotIn(secret, json.dumps(result))
        self.assertEqual(self.http.received[-1][1], "Bearer " + secret)

    def test_req_x_013_writes_require_opt_in_idempotency_and_valid_request_body(self):
        self.case["method"] = "POST"
        self.run_plan(2)
        self.assertEqual(self.http.received, [])
        self.case["allowWrite"] = True
        self.case["body"] = {"id": 2, "status": "A"}
        self.run_plan(2)
        headers = self.folder / "headers.json"
        headers.write_text(json.dumps({"Idempotency-Key": "runtime-case-key"}))
        headers.chmod(0o600)
        self.case["headersFile"] = str(headers)
        self.case["body"] = {"id": "bad", "status": "A"}
        self.run_plan(1)
        self.assertEqual(self.http.received, [])
        self.case["body"] = {"id": 2, "status": "A"}
        self.run_plan(0)
        self.assertEqual(self.http.received[-1][1], "runtime-case-key")


if __name__ == "__main__":
    unittest.main()
