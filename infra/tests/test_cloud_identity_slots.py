"""Actual credential HTTP client and apply entrypoint must cover every confirmed purpose."""
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "tests/infra"))
import test_identity_credentials as credential_fixture
import test_identity_apply as apply_fixture

SLOTS = {
    "m1-seat": {"D_IDENTITY_AUDIT_TOKEN", "M1_CHECKIN_CONFIG_TOKEN", "D_NOTIFY_M1_TOKEN"},
    "m3-ticket": {"M3_SERVICE_TOKEN", "D_NOTIFY_M3_TOKEN", "M3_IDENTITY_SERVICE_TOKEN"},
}


class CredentialSlotsTest(unittest.TestCase):
    def test_req_d_002_real_http_renew_and_revoke_publish_all_consumer_slots(self):
        for service, names in SLOTS.items():
            with self.subTest(service=service):
                fixture = credential_fixture.IdentityCredentialsTest()
                fixture.setUp()
                try:
                    fixture.environment["IDENTITY_SERVICE"] = service
                    fixture.state["service"] = service
                    fixture.issue()
                    fixture.env_file.write_text("D_SPACE_AUDIT_TOKEN=other.fixture.proof\n")
                    fixture.env_file.chmod(0o600)
                    result = fixture.run_client("renew")
                    self.assertEqual(0, result.returncode, result.stderr)
                    values = dict(line.split("=", 1) for line in fixture.env_file.read_text().splitlines())
                    self.assertEqual(names | {"D_SPACE_AUDIT_TOKEN"}, set(values))
                    issued = json.loads(fixture.tokens.read_text())["accessToken"]
                    self.assertEqual({issued}, {values[name] for name in names})
                    self.assertNotIn(issued, result.stdout + result.stderr)
                    self.assertEqual(0, fixture.run_client("revoke").returncode)
                    values = dict(line.split("=", 1) for line in fixture.env_file.read_text().splitlines())
                    self.assertEqual({""}, {values[name] for name in names})
                    self.assertEqual("other.fixture.proof", values["D_SPACE_AUDIT_TOKEN"])
                finally:
                    fixture.tearDown()

    def test_req_d_002_allowlist_and_apply_slot_mapping_are_aligned(self):
        credentials = importlib.import_module("identity_credentials")
        apply = importlib.import_module("identity_apply_token")
        files = importlib.import_module("identity_secret_files")
        for service, names in SLOTS.items():
            self.assertEqual(names, set(credentials.ENV_NAMES[service]))
            self.assertEqual(names, set(apply.NAMES[service]))
            self.assertTrue(names.issubset(files.TOKEN_NAMES))

    def test_req_d_002_apply_reads_all_slots_and_clears_stale_shell_values(self):
        for service, names in SLOTS.items():
            with self.subTest(service=service):
                fixture = apply_fixture.IdentityApplyTest()
                fixture.setUp()
                try:
                    fixture.token_file.write_text("".join(name + "=new.fixture.proof\n" for name in sorted(names)))
                    fixture.environment.update({name: "old.shell.proof" for name in names})
                    binary = Path(fixture.environment["PATH"].split(os.pathsep)[0]) / "docker"
                    binary.write_text("#!/usr/bin/env python3\nimport json,os,sys\nfrom pathlib import Path\n"
                                      "Path(os.environ['CAPTURE_DOCKER']).write_text(json.dumps({"
                                      "'args':sys.argv[1:],'leaked':any(k in os.environ for k in "
                                      + repr(sorted(names)) + ")}))\n")
                    result = fixture.run_apply(service=service)
                    self.assertEqual(0, result.returncode, result.stderr)
                    data = json.loads(fixture.capture.read_text())
                    self.assertFalse(data["leaked"])
                    self.assertNotIn("new.fixture.proof", data["args"])
                    self.assertEqual(service, data["args"][-1])
                    fixture.capture.unlink()
                    missing = sorted(names)[0]
                    fixture.token_file.write_text("".join(name + "=new.fixture.proof\n"
                                                         for name in sorted(names - {missing})))
                    result = fixture.run_apply(service=service)
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn("MISSING_SERVICE_TOKEN", result.stderr)
                    self.assertFalse(fixture.capture.exists())
                finally:
                    fixture.tearDown()


if __name__ == "__main__":
    unittest.main()
