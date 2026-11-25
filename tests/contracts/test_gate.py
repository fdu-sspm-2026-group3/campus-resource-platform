"""REQ-X-013: actual Make graph and real HTTP bodies must fail closed in acceptance."""
import copy
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
import yaml
import test_runtime as sockets
from test_diff import ROOT, contract


class GateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.folder = Path(self.temp.name)
        self.http = ThreadingHTTPServer(("127.0.0.1", 0), sockets.Handler)
        self.http.status, self.http.media, self.http.received = 200, "application/json", []
        self.http.body = b'{"id":4,"status":"A"}'
        self.thread = threading.Thread(target=self.http.serve_forever, daemon=True)
        self.thread.start()
        self.spec = contract()
        self.spec["paths"]["/items"]["get"] = copy.deepcopy(self.spec["paths"]["/items"]["post"])
        operation = self.spec["paths"]["/items"]["get"]
        operation.pop("requestBody")
        operation["responses"]["200"] = operation["responses"].pop("201")
        operation["responses"]["401"] = {
            "content": {"application/json": {"schema": {"type": "object", "required": ["code"],
                                                       "properties": {"code": {"const": "UNAUTHENTICATED"}}}}}}
        self.case = {"id": "success", "contract": str(self.folder / "contract.yaml"),
                     "path": "/items", "method": "GET", "expectStatus": [200],
                     "baseUrl": f"http://127.0.0.1:{self.http.server_port}"}
        self.plan = self.folder / "plan.json"
        self.env = {**os.environ, "CONTRACT_SCHEMA_RUNTIME_PLAN": str(self.plan)}
        for key in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL"):
            self.env.pop(key, None)

    def tearDown(self):
        self.http.shutdown()
        self.http.server_close()
        self.thread.join()
        self.temp.cleanup()

    def make(self, *args):
        return subprocess.run(["make", "--no-print-directory", *args,
                               "PYTHON=" + sys.executable], cwd=ROOT, env=self.env,
                              capture_output=True, text=True, timeout=20)

    def write_plan(self, cases=None):
        (self.folder / "contract.yaml").write_text(yaml.safe_dump(self.spec))
        self.plan.write_text(json.dumps({"version": 1, "cases": [self.case] if cases is None else cases}))
        self.plan.chmod(0o600)

    def test_req_x_013_gate_adds_static_and_opt_in_ct_without_replacing_original_recipe(self):
        gate = ROOT / "scripts/contracts/gate.mk"
        for plan in ("", str(self.plan)):
            result = self.make("-n", "-f", "Makefile", "-f", str(gate), "ct",
                               "ENV=test", "CONTRACT_SCHEMA_RUNTIME_PLAN=" + plan)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("scripts/check-contract.sh --runtime", result.stdout)
            self.assertEqual(result.stdout.count("scripts/contracts/check.py runtime"), bool(plan))
        result = self.make("-n", "-f", "Makefile", "-f", str(gate), "check-contract",
                           "CONTRACT_SCHEMA_BASE=origin/main")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('check.py diff --base "origin/main"', result.stdout)
        self.assertIn("scripts/check-contract.sh", result.stdout)

    def test_req_x_013_acceptance_rejects_error_only_and_success_only_body_coverage(self):
        self.write_plan()
        result = self.make("-f", "scripts/contracts/gate.mk", "contract-schema-acceptance", "ENV=test")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("SUCCESS_AND_ERROR_BODY_COVERAGE_REQUIRED", result.stdout)
        self.http.status, self.http.body = 401, b'{"code":"UNAUTHENTICATED"}'
        self.case["expectStatus"] = [401]
        self.write_plan()
        result = self.make("-f", "scripts/contracts/gate.mk", "contract-schema-acceptance", "ENV=test")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("SUCCESS_AND_ERROR_BODY_COVERAGE_REQUIRED", result.stdout)
        self.assertEqual(len(self.http.received), 2)

    def test_req_x_013_acceptance_validates_actual_success_and_error_and_keeps_enum_gate(self):
        error = copy.deepcopy(self.case)
        error.update(id="error", method="GET", path="/error", expectStatus=[401])
        self.spec["paths"]["/error"] = {"get": copy.deepcopy(self.spec["paths"]["/items"]["get"])}
        def dispatch(handler):
            handler.server.received.append(handler.path)
            fail = handler.path == "/error"
            handler.send_response(401 if fail else 200)
            handler.send_header("Content-Type", "application/json")
            handler.end_headers()
            handler.wfile.write(b'{"code":"UNAUTHENTICATED"}' if fail else handler.server.body)
        # Only the server fixture changes; production transport, parser and evaluator run unchanged.
        self.http.RequestHandlerClass = type("BodyHandler", (sockets.Handler,), {"do_GET": dispatch})
        self.write_plan([self.case, error])
        result = self.make("-f", "scripts/contracts/gate.mk", "contract-schema-acceptance", "ENV=test")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        report = json.loads(result.stdout)
        self.assertEqual((report["successBodies"], report["errorBodies"]), (1, 1))
        self.http.body = b'{"id":4,"status":"NEW_UNKNOWN_ENUM"}'
        result = self.make("-f", "scripts/contracts/gate.mk", "contract-schema-acceptance", "ENV=test")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("ENUM", result.stdout)
        self.assertNotIn("NEW_UNKNOWN_ENUM", result.stdout + result.stderr)
        self.assertEqual(len(self.http.received), 4)

    def test_req_x_013_explicit_acceptance_without_plan_cannot_pass(self):
        self.env.pop("CONTRACT_SCHEMA_RUNTIME_PLAN")
        result = self.make("-f", "scripts/contracts/gate.mk", "contract-schema-acceptance", "ENV=test")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("RUNTIME_PLAN_REQUIRED", result.stdout)
        self.assertEqual(self.http.received, [])

    def test_req_x_013_raw_runtime_still_supports_owner_separate_error_phase(self):
        self.http.status, self.http.body = 401, b'{"code":"UNAUTHENTICATED"}'
        self.case["expectStatus"] = [401]
        self.write_plan()
        result = self.make("-f", "scripts/contracts/gate.mk", "contract-schema-runtime", "ENV=test")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(json.loads(result.stdout)["errorBodies"], 1)
        self.assertEqual(len(self.http.received), 1)

    def test_req_x_013_body_coverage_requirement_does_not_leak_into_other_make_targets(self):
        target = self.folder / "Makefile"
        target.write_text(f"include {ROOT / 'scripts/contracts/gate.mk'}\nprobe:\n"
                          "\t@" + sys.executable + " -c 'import os; print(os.getenv("
                          "\"CONTRACT_SCHEMA_REQUIRE_BODY_COVERAGE\", \"unset\"))'\n")
        result = self.make("-f", str(target), "probe")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "unset")

    def test_req_x_013_ci_candidate_requires_dependency_full_history_and_no_failure_masking(self):
        snippet = yaml.safe_load((ROOT / "scripts/contracts/candidates/ci-steps.yaml").read_text())
        static = snippet["contract"]
        self.assertTrue(any("tests/infra/requirements.txt" in step.get("run", "") for step in static))
        checkout = next(step for step in static if step.get("uses", "").startswith("actions/checkout@"))
        self.assertEqual(checkout["with"]["fetch-depth"], 0)
        command = next(step["run"] for step in static if "contract-schema-ci" in step.get("run", ""))
        self.assertIn("CONTRACT_SCHEMA_BASE", command)
        for step in [*static, *snippet["runtime"]]:
            self.assertFalse(step.get("continue-on-error", False))
            self.assertNotIn("|| true", step.get("run", ""))
        runtime = snippet["runtime"][-1]
        self.assertIn("CONTRACT_SCHEMA_RUNTIME_PLAN", runtime["if"])
        self.assertIn("contract-schema-acceptance", runtime["run"])


if __name__ == "__main__":
    unittest.main()
