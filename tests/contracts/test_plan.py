"""REQ-X-013: generate an executable read-only plan from actual contract servers."""
import copy
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
import yaml
from test_diff import ROOT


class PlanTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.folder = Path(self.temp.name)
        self.repo = self.folder / "repo"
        shutil.copytree(ROOT / "contracts", self.repo / "contracts")
        self.headers = self.folder / "student.json"
        self.marker = "private-bearer-plan-test-marker"
        self.headers.write_text(json.dumps({"Authorization": "Bearer " + self.marker}))
        self.headers.chmod(0o600)
        self.source = self.folder / "source.json"
        self.output = self.folder / "plan.json"
        services = ["m1-seat", "m2-room", "m3-ticket", "d-identity", "d-space", "d-notify"]
        self.settings = {"version": 1, "environment": "test", "studentHeadersFile": str(self.headers),
                         "origins": {name: "http://localhost:" + str(28081 + i)
                                     for i, name in enumerate(services)}}
        self.env = {**os.environ, "ENV": "test", "CONTRACT_SCHEMA_REPO_ROOT": str(self.repo),
                    "CONTRACT_SCHEMA_PLAN_SOURCE": str(self.source),
                    "CONTRACT_SCHEMA_PLAN_OUTPUT": str(self.output)}

    def tearDown(self):
        self.temp.cleanup()

    def run_plan(self, status=0, *, write=True):
        if write:
            self.source.write_text(json.dumps(self.settings))
            self.source.chmod(0o600)
        result = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/contracts/plan.py")],
                                env=self.env, capture_output=True, text=True)
        self.assertEqual(result.returncode, status, result.stdout + result.stderr)
        self.assertNotIn(self.marker, result.stdout + result.stderr)
        self.assertNotIn("Traceback", result.stdout + result.stderr)
        return result

    def test_req_x_013_plan_uses_six_real_contracts_paging_and_v2_server(self):
        result = self.run_plan()
        self.assertEqual(json.loads(result.stdout), {"cases": 16, "result": "PLAN_CREATED"})
        plan = json.loads(self.output.read_text())
        self.assertEqual(plan["version"], 1)
        self.assertEqual(stat.S_IMODE(self.output.stat().st_mode), 0o600)
        self.assertNotIn(self.marker, self.output.read_text())
        cases = {case["id"]: case for case in plan["cases"]}
        self.assertEqual(cases["m1-seat-success"]["query"], {"page": 0, "size": 20})
        self.assertEqual(cases["m2-room-success"]["query"], {"page": 1, "pageSize": 20})
        self.assertEqual(cases["m3-ticket-success"]["query"], {"page": 0, "size": 20})
        self.assertEqual(cases["d-notify-success"]["query"], {"page": 0, "size": 20})
        v2 = cases["d-space-v2-success"]
        self.assertEqual(v2["baseUrl"] + v2["path"],
                         "http://localhost:28085/api/d/space/v2/consumer/rooms")
        m2v2 = cases["m2-room-v2-success"]
        self.assertEqual(m2v2["baseUrl"] + m2v2["path"],
                         "http://localhost:28082/api/m2/v2/room-bookings")
        self.assertTrue(m2v2["contract"].endswith("/contracts/m2-room.v2.yaml"))
        self.assertEqual(m2v2["query"], {"page": 1, "pageSize": 20})
        self.assertEqual(cases["m2-room-v2-unauthenticated"]["expectStatus"], [401])
        for case in cases.values():
            self.assertEqual(case["method"], "GET")
            self.assertNotIn("allowWrite", case)
            self.assertNotIn("body", case)
            if case["expectStatus"] == [401]:
                self.assertNotIn("headersFile", case)
            elif case["id"] != "public-jwks":
                self.assertEqual(case["headersFile"], str(self.headers))

    def test_req_x_013_plan_requires_explicit_test_environment_and_complete_origins(self):
        for change in ("environment", "origin"):
            with self.subTest(change=change):
                settings = copy.deepcopy(self.settings)
                if change == "environment":
                    self.settings["environment"] = "prod"
                else:
                    self.settings["origins"].pop("m2-room")
                self.run_plan(2)
                self.assertFalse(self.output.exists())
                self.settings = settings
        self.env["ENV"] = "dev"
        self.run_plan(2)
        self.assertFalse(self.output.exists())

    def test_req_x_013_plan_rejects_untrusted_origins_and_server_mismatch(self):
        for origin in ("http://example.invalid", "http://user:secret@localhost:28081",
                       "http://localhost:28081/path", "http://localhost:28081?token=marker",
                       "http://localhost:9999"):
            self.settings["origins"]["m1-seat"] = origin
            self.run_plan(2)
            self.assertFalse(self.output.exists())

    def test_req_x_013_plan_rejects_unsafe_source_headers_and_output(self):
        self.run_plan()
        self.output.unlink()
        self.headers.chmod(0o644)
        self.run_plan(2)
        self.assertFalse(self.output.exists())
        self.headers.chmod(0o600)
        self.source.write_text(json.dumps(self.settings))
        self.source.chmod(0o600)
        os.link(self.source, self.folder / "hardlink.json")
        self.run_plan(2, write=False)
        self.assertFalse(self.output.exists())
        (self.folder / "hardlink.json").unlink()
        symlink = self.folder / "symlink.json"
        symlink.symlink_to(self.source)
        self.env["CONTRACT_SCHEMA_PLAN_SOURCE"] = str(symlink)
        self.run_plan(2, write=False)
        self.env["CONTRACT_SCHEMA_PLAN_SOURCE"] = str(self.source)
        symlink.unlink()
        self.output.symlink_to(self.headers)
        self.run_plan(2)
        self.assertIn(self.marker, self.headers.read_text())

    def test_req_x_013_plan_never_overwrites_existing_output_or_partial_input(self):
        self.output.write_text("existing-plan")
        self.output.chmod(0o600)
        self.run_plan(2)
        self.assertEqual(self.output.read_text(), "existing-plan")
        self.output.unlink()
        (self.repo / "contracts/m3-ticket.v1.yaml").unlink()
        self.run_plan(2)
        self.assertFalse(self.output.exists())

    def test_req_x_013_plan_requires_valid_bearer_and_safe_headers(self):
        for value in ({}, {"Authorization": "Basic marker"},
                      {"Authorization": "Bearer marker", "Host": "example.invalid"},
                      {"Authorization": "Bearer marker\r\nInjected: yes"},
                      {"Authorization": "Bearer marker", "bad header": "value"}):
            self.headers.write_text(json.dumps(value))
            self.run_plan(2)
            self.assertFalse(self.output.exists())

    def test_req_x_013_plan_rejects_missing_body_schema_before_creating_file(self):
        path = self.repo / "contracts/m2-room.v1.yaml"
        document = yaml.safe_load(path.read_text())
        document["paths"]["/room-bookings"]["get"]["responses"]["200"] = {"description": "no schema"}
        path.write_text(yaml.safe_dump(document))
        self.run_plan(2)
        self.assertFalse(self.output.exists())

    def test_req_x_013_plan_requires_m2_v2_contract_and_response_schema(self):
        path = self.repo / "contracts/m2-room.v2.yaml"
        document = path.read_text()
        path.unlink()
        self.run_plan(2)
        self.assertFalse(self.output.exists())
        data = yaml.safe_load(document)
        data["paths"]["/room-bookings"]["get"]["responses"]["401"] = {"description": "missing schema"}
        path.write_text(yaml.safe_dump(data))
        self.run_plan(2)
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
