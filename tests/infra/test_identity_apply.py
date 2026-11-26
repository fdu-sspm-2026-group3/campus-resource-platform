"""Only the Docker executable is replaced; actual Make and apply guards execute."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class IdentityApplyTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.folder = Path(self.directory.name)
        self.token_file = self.folder / "tokens.env"
        self.token_file.write_text("D_IDENTITY_AUDIT_TOKEN=a.b.c\nM1_CHECKIN_CONFIG_TOKEN=a.b.c\n"
                                   "D_NOTIFY_M1_TOKEN=a.b.c\n")
        self.token_file.chmod(0o600)
        self.normal_env = self.folder / "normal.env"
        self.normal_env.write_text("POSTGRES_DB_SUFFIX=dev\n")
        self.capture = self.folder / "docker-call.json"
        binary = self.folder / "bin"
        binary.mkdir(mode=0o700)
        stub = binary / "docker"
        stub.write_text("#!/usr/bin/env python3\nimport json,os,sys\nfrom pathlib import Path\n"
                        "Path(os.environ['CAPTURE_DOCKER']).write_text(json.dumps({'args':sys.argv[1:],"
                        "'leaked':any(k in os.environ for k in ['D_SPACE_AUDIT_TOKEN','D_IDENTITY_AUDIT_TOKEN','M1_CHECKIN_CONFIG_TOKEN'])}))\n")
        stub.chmod(0o700)
        self.environment = dict(os.environ, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                                CAPTURE_DOCKER=str(self.capture), D_IDENTITY_AUDIT_TOKEN="old.shell.token",
                                M1_CHECKIN_CONFIG_TOKEN="old.config.token")
        # Each fixture selects its own environment; overlays are supplied by individual tests.
        for name in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "MAKEOVERRIDES",
                     "COMPOSE_FILES", "ENV_FILE", "ENV"):
            self.environment.pop(name, None)

    def tearDown(self):
        self.directory.cleanup()

    def run_apply(self, environment="dev", service="m1-seat", extra=None):
        command = ["make", "identity-apply-token", "ENV=" + environment, "IDENTITY_SERVICE=" + service,
                   "ENV_FILE=" + str(self.normal_env), "IDENTITY_TOKEN_ENV_FILE=" + str(self.token_file),
                   "APPROVED="]
        command.extend(extra or [])
        return subprocess.run(command, cwd=ROOT, env=self.environment, capture_output=True, text=True, timeout=10)

    def test_req_d_004_apply_recreates_only_selected_consumer_with_file_credentials(self):
        result = self.run_apply()
        self.assertEqual(0, result.returncode)
        data = json.loads(self.capture.read_text())
        args = data["args"]
        self.assertEqual(["-d", "--no-build", "--no-deps", "--force-recreate", "m1-seat"], args[-5:])
        self.assertIn("--wait", args)
        self.assertIn("--wait-timeout", args)
        self.assertIn(str(self.token_file), args)
        self.assertIn("csp-dev", args)
        self.assertNotIn("a.b.c", args)
        self.assertNotIn("old.shell.token", args)
        self.assertFalse(data["leaked"])

    def test_req_d_004_apply_rejects_unwired_service_without_docker_call(self):
        result = self.run_apply(service="d-notify")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UNWIRED_CONSUMER", result.stderr)
        self.assertFalse(self.capture.exists())

    def test_req_d_004_apply_keeps_existing_production_approval_boundary(self):
        result = self.run_apply(environment="prod")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("PRODUCTION_APPROVAL_REQUIRED", result.stderr)
        self.assertFalse(self.capture.exists())

    def test_req_d_004_apply_rejects_world_readable_token_file_before_docker(self):
        self.token_file.chmod(0o644)
        result = self.run_apply()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UNSAFE_SECRET_FILE", result.stderr)
        self.assertFalse(self.capture.exists())

    def test_req_d_004_environment_prefix_preserves_runtime_and_variable_files(self):
        override = self.folder / "runtime.json"
        override.write_text('{"services":{}}')
        files = ("-f infra/compose/docker-compose.base.yml -f infra/compose/docker-compose.dev.yml"
                 + " -f " + str(override))
        environment = dict(self.environment, COMPOSE_FILES=files, ENV_FILE=str(self.normal_env))
        result = subprocess.run(["make", "identity-apply-token", "ENV=dev", "IDENTITY_SERVICE=m1-seat",
                                 "IDENTITY_TOKEN_ENV_FILE=" + str(self.token_file)], cwd=ROOT,
                                env=environment, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode)
        args = json.loads(self.capture.read_text())["args"]
        self.assertIn(str(override), args)
        self.assertIn(str(self.normal_env), args)

    def test_req_d_004_apply_preserves_explicit_jar_overlay(self):
        override = self.folder / "runtime.json"
        override.write_text('{"services":{}}')
        files = ("-f infra/compose/docker-compose.base.yml -f infra/compose/docker-compose.dev.yml"
                 + " -f " + str(override))
        result = self.run_apply(extra=["COMPOSE_FILES=" + files])
        self.assertEqual(0, result.returncode)
        self.assertIn(str(override), json.loads(self.capture.read_text())["args"])

    def test_req_d_004_parent_test_make_does_not_pollute_dev_fixtures(self):
        files = ("-f infra/compose/docker-compose.base.yml"
                 " -f infra/compose/docker-compose.test.yml")
        if os.getenv("IDENTITY_APPLY_PARENT_PROBE") == "1":
            # The nested suite proves the actual parent export, without recursing again.
            self.assertEqual("test", os.environ["ENV"])
            self.assertEqual(files, os.environ["COMPOSE_FILES"])
            return
        environment = dict(self.environment, PATH=os.environ["PATH"],
                           IDENTITY_APPLY_PARENT_PROBE="1", COMPOSE_FILES=files)
        for name in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "MAKEOVERRIDES"):
            environment.pop(name, None)
        command = ["make", "--no-print-directory", "test-identity-tools", "ENV=test",
                   "PYTHON=" + sys.executable]
        result = subprocess.run(command, cwd=ROOT, env=environment, capture_output=True,
                                text=True, timeout=90)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("Ran 34 tests", result.stderr)
        self.assertIn("\nOK\n", result.stderr)

    def test_req_d_004_explicit_wrong_environment_still_rejected_before_docker(self):
        files = ("-f infra/compose/docker-compose.base.yml"
                 " -f infra/compose/docker-compose.test.yml")
        result = self.run_apply(extra=["COMPOSE_FILES=" + files])
        self.assertNotEqual(0, result.returncode)
        self.assertIn("INVALID_COMPOSE_CONFIG", result.stderr)
        self.assertFalse(self.capture.exists())

    def test_req_d_005_apply_refuses_partial_m1_credentials_before_docker(self):
        self.token_file.write_text("D_IDENTITY_AUDIT_TOKEN=a.b.c\n")
        result = self.run_apply()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("MISSING_SERVICE_TOKEN", result.stderr)
        self.assertFalse(self.capture.exists())

    def test_req_d_005_apply_refuses_different_config_and_audit_tokens(self):
        self.token_file.write_text("D_IDENTITY_AUDIT_TOKEN=a.b.c\nM1_CHECKIN_CONFIG_TOKEN=d.e.f\n"
                                   "D_NOTIFY_M1_TOKEN=a.b.c\n")
        result = self.run_apply()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("SERVICE_TOKEN_MISMATCH", result.stderr)
        self.assertFalse(self.capture.exists())

    def test_req_d_005_apply_allows_explicit_clear_of_both_m1_slots(self):
        self.token_file.write_text("D_IDENTITY_AUDIT_TOKEN=\nM1_CHECKIN_CONFIG_TOKEN=\nD_NOTIFY_M1_TOKEN=\n")
        self.assertEqual(0, self.run_apply().returncode)
        self.assertTrue(self.capture.exists())

    def test_req_x_006_apply_m2_and_m3_recreates_only_business_consumer(self):
        for service, values in (
                ("m2-room", "M2_SERVICE_TOKEN=a.b.c\n"),
                ("m3-ticket", "M3_SERVICE_TOKEN=a.b.c\nD_NOTIFY_M3_TOKEN=a.b.c\n"
                              "M3_IDENTITY_SERVICE_TOKEN=a.b.c\n")):
            with self.subTest(service=service):
                self.token_file.write_text(values)
                result = self.run_apply(service=service)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(service, json.loads(self.capture.read_text())["args"][-1])


if __name__ == "__main__":
    unittest.main()
