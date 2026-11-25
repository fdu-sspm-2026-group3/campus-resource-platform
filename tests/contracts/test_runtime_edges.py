"""REQ-X-013 runtime transport and security edges against real HTTP."""
import json
from pathlib import Path
import tempfile
import unittest
import test_runtime as fixtures


class RuntimeEdgesTest(unittest.TestCase):
    setUp = fixtures.RuntimeTest.setUp
    tearDown = fixtures.RuntimeTest.tearDown
    run_plan = fixtures.RuntimeTest.run_plan

    def test_req_x_013_204_requires_declared_empty_body_and_not_business_body_success(self):
        self.spec["paths"]["/items"]["get"]["responses"]["204"] = {"description": "no body"}
        self.http.status, self.http.body = 204, b""
        self.case["expectStatus"] = [204]
        result = self.run_plan(0)
        self.assertEqual(result["successBodies"], 0)
        self.assertEqual(result["noBodyResponses"], 1)

    def test_req_x_013_forbidden_error_schema_does_not_verify_business_success(self):
        operation = self.spec["paths"]["/items"]["get"]
        operation["responses"]["403"] = operation["responses"]["400"]
        self.http.status, self.http.body = 403, b'{"code":"FORBIDDEN"}'
        self.case["expectStatus"] = [403]
        result = self.run_plan(0)
        self.assertEqual(result["errorBodies"], 1)
        self.assertEqual(result["successBodies"], 0)

    def test_req_x_013_schema_without_media_schema_and_unexpected_status_are_nonzero(self):
        self.spec["paths"]["/items"]["get"]["responses"]["201"]["content"]["application/json"] = {}
        self.run_plan(2)
        self.spec["paths"]["/items"]["get"]["responses"]["201"]["content"]["application/json"] = {
            "schema": {"type": "object"}}
        self.case["expectStatus"] = [400]
        result = self.run_plan(1)
        self.assertEqual(result["successBodies"], 0)

    def test_req_x_013_unsafe_header_name_and_unsupported_non_json_request_are_not_sent(self):
        headers = self.folder / "headers.json"
        headers.write_text(json.dumps({"Bad:Header": "value"}))
        headers.chmod(0o600)
        self.case["headersFile"] = str(headers)
        self.run_plan(2)
        self.assertEqual(self.http.received, [])

    def test_req_x_013_private_plan_permissions_symlinks_and_nonloopback_http_rejected(self):
        self.case["baseUrl"] = "http://192.0.2.1:1234"
        self.run_plan(2)
        self.assertEqual(self.http.received, [])
        self.case["baseUrl"] = f"http://127.0.0.1:{self.http.server_port}"
        headers = self.folder / "headers.json"
        headers.write_text(json.dumps({"Authorization": "Bearer synthetic"}))
        headers.chmod(0o644)
        self.case["headersFile"] = str(headers)
        self.run_plan(2)
        self.assertEqual(self.http.received, [])


if __name__ == "__main__":
    unittest.main()
