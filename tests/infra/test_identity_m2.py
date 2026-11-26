"""G2-15-T3: actual credential/apply clients and Compose rendering, no running stack changes."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import test_identity_credentials as credentials_fixture
import test_identity_apply as apply_fixture

ROOT = Path(__file__).resolve().parents[2]
TOKEN_NAME = "M1_M2_SERVICE_TOKEN"
URLS = {
    "D_IDENTITY_JWKS_URI": "http://d-identity:8080/api/d/identity/v1/.well-known/jwks.json",
    "D_IDENTITY_BASE_URL": "http://d-identity:8080/api/d/identity/v1",
    "D_SPACE_BASE_URL": "http://d-space:8080/api/d/space/v1",
    "M1_BASE_URL": "http://m1-seat:8080/api/m1/v1",
}


def values(path):
    return dict(line.split("=", 1) for line in path.read_text().splitlines()
                if line and not line.startswith("#") and "=" in line)


class M2CredentialsTest(unittest.TestCase):
    # Reuse transport/secret fixtures without inheriting and re-running the M1 test suite.
    run_client = credentials_fixture.IdentityCredentialsTest.run_client
    issue = credentials_fixture.IdentityCredentialsTest.issue
    tearDown = credentials_fixture.IdentityCredentialsTest.tearDown

    def setUp(self):
        credentials_fixture.IdentityCredentialsTest.setUp(self)
        self.state["service"] = "m2-room"
        self.environment.update(IDENTITY_SERVICE="m2-room", IDENTITY_GRANTS="[]")

    def test_req_m2_002_renew_publishes_private_m2_token_without_extra_grants_or_secret_output(self):
        account = self.issue()
        requests = [body for path, _, body in self.state["requests"] if path == "service-accounts"]
        self.assertEqual("m2-room", requests[0]["service"])
        self.assertEqual([], requests[0]["permissions"])
        self.env_file.write_text("D_SPACE_AUDIT_TOKEN=other.fixture.token\n")
        self.env_file.chmod(0o600)
        previous = None
        for _ in range(2):
            result = self.run_client("renew")
            self.assertEqual(0, result.returncode, result.stderr)
            data = json.loads(self.tokens.read_text())
            current = data["accessToken"]
            self.assertEqual((101, "m2-room", "dev"), (data["id"], data["service"], data["environment"]))
            self.assertEqual({TOKEN_NAME: current, "D_SPACE_AUDIT_TOKEN": "other.fixture.token"}, values(self.env_file))
            self.assertTrue(previous != current)
            previous = current
            self.assertTrue(current not in result.stdout + result.stderr)
            self.assertTrue(account["password"] not in result.stdout + result.stderr)
            for path in (self.credentials, self.tokens, self.env_file):
                self.assertEqual(0o600, path.stat().st_mode & 0o777)

    def test_req_m2_002_failed_or_mismatched_renewal_preserves_both_previous_outputs(self):
        self.issue()
        self.assertEqual(0, self.run_client("renew").returncode)
        before = self.tokens.read_bytes(), self.env_file.read_bytes()
        cases = [("bad_subject", True, "SUBJECT_MISMATCH"),
                 ("token_service", "m1-seat", "SUBJECT_MISMATCH"),
                 ("deny_login", True, "HTTP_401"), ("service_failures", 3, "HTTP_503")]
        for name, value, error in cases:
            with self.subTest(failure=name):
                self.state.update(bad_subject=False, deny_login=False, service_failures=0, token_service="m2-room")
                self.state[name] = value
                result = self.run_client("renew")
                self.assertNotEqual(0, result.returncode)
                self.assertIn(error, result.stderr)
                self.assertEqual(before, (self.tokens.read_bytes(), self.env_file.read_bytes()))

    def test_req_m2_002_revoke_clears_only_m2_and_keeps_other_consumers(self):
        self.issue()
        others = {"D_SPACE_AUDIT_TOKEN": "space.fixture.token", "D_IDENTITY_AUDIT_TOKEN": "seat.fixture.token",
                  "M1_CHECKIN_CONFIG_TOKEN": "seat.fixture.token"}
        self.env_file.write_text("".join(key + "=" + value + "\n" for key, value in others.items()))
        self.env_file.chmod(0o600)
        self.assertEqual(0, self.run_client("renew").returncode)
        for _ in range(2):
            self.assertEqual(0, self.run_client("revoke").returncode)
        self.assertEqual(dict(others, **{TOKEN_NAME: ""}), values(self.env_file))
        self.assertNotIn("password", json.loads(self.credentials.read_text()))
        self.assertNotIn("accessToken", json.loads(self.tokens.read_text()))
        self.assertEqual(1, len(set(self.state["revokes"])))

    def test_req_m2_002_m1_renewal_does_not_replace_an_existing_m2_token(self):
        self.state["service"] = "m1-seat"
        self.environment.update(IDENTITY_SERVICE="m1-seat", IDENTITY_GRANTS="AUDIT_SUBMIT")
        self.issue()
        self.env_file.write_text(TOKEN_NAME + "=m2.fixture.token\n")
        self.env_file.chmod(0o600)
        self.assertEqual(0, self.run_client("renew").returncode)
        stored = values(self.env_file)
        current = json.loads(self.tokens.read_text())["accessToken"]
        self.assertEqual("m2.fixture.token", stored[TOKEN_NAME])
        self.assertEqual(current, stored["D_IDENTITY_AUDIT_TOKEN"])
        self.assertEqual(current, stored["M1_CHECKIN_CONFIG_TOKEN"])

    def test_req_m2_002_renew_and_apply_keeps_explicit_runtime_files_and_targets_m2(self):
        self.issue()
        capture = self.folder / "docker.json"
        binary = self.folder / "bin"
        binary.mkdir(mode=0o700)
        docker = binary / "docker"
        docker.write_text("#!/usr/bin/env python3\nimport json,os,sys\nfrom pathlib import Path\n"
                          "Path(os.environ['CAPTURE_DOCKER']).write_text(json.dumps(sys.argv[1:]))\n")
        docker.chmod(0o700)
        override = self.folder / "runtime.json"
        override.write_text('{"services":{}}')
        normal = self.folder / "normal.env"
        normal.write_text("POSTGRES_DB_SUFFIX=dev\nM1_M2_SERVICE_SUBJECT=101\n")
        files = ("-f infra/compose/docker-compose.base.yml -f infra/compose/docker-compose.dev.yml"
                 + " -f " + str(override))
        child = dict(self.environment, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                     CAPTURE_DOCKER=str(capture), COMPOSE_FILES=files, ENV_FILE=str(normal))
        result = subprocess.run(["make", "identity-service-renew", "ENV=dev", "IDENTITY_APPLY=1"],
                                cwd=ROOT, env=child, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        args = json.loads(capture.read_text())
        self.assertEqual("m2-room", args[-1])
        for path in (normal, self.env_file, override):
            self.assertIn(str(path), args)
        issued = json.loads(self.tokens.read_text())["accessToken"]
        self.assertEqual(issued, values(self.env_file)[TOKEN_NAME])
        self.assertNotIn(issued, args)
        self.assertNotIn(issued, result.stdout + result.stderr)


class M2ApplyTest(unittest.TestCase):
    tearDown = apply_fixture.IdentityApplyTest.tearDown

    def setUp(self):
        apply_fixture.IdentityApplyTest.setUp(self)
        self.token_file.write_text(TOKEN_NAME + "=m2.fixture.token\n")
        self.environment[TOKEN_NAME] = "stale.shell.token"

    def apply(self, environment="dev", files=None):
        self.normal_env.write_text("POSTGRES_DB_SUFFIX=" + environment + "\nM1_M2_SERVICE_SUBJECT=101\n")
        files = files or ("-f infra/compose/docker-compose.base.yml -f infra/compose/docker-compose."
                          + environment + ".yml")
        return apply_fixture.IdentityApplyTest.run_apply(
            self, environment, "m2-room", ["COMPOSE_FILES=" + files])

    def test_req_m2_002_apply_only_recreates_m2_and_preserves_runtime_overrides(self):
        override = self.folder / "runtime.json"
        override.write_text('{"services":{}}')
        for environment in ("dev", "test"):
            with self.subTest(environment=environment):
                files = ("-f infra/compose/docker-compose.base.yml -f infra/compose/docker-compose."
                         + environment + ".yml -f " + str(override))
                result = self.apply(environment, files)
                self.assertEqual(0, result.returncode, result.stderr)
                data = json.loads(self.capture.read_text())
                args = data["args"]
                self.assertEqual(["-d", "--no-build", "--no-deps", "--force-recreate", "m2-room"], args[-5:])
                self.assertIn("--wait", args)
                self.assertIn("--wait-timeout", args)
                self.assertIn("csp-" + environment, args)
                self.assertIn(str(override), args)
                env_paths = [args[i + 1] for i, value in enumerate(args) if value == "--env-file"]
                self.assertEqual([str(self.normal_env), str(self.token_file)], env_paths)
                self.assertFalse(data["leaked"])
                for secret in ("m2.fixture.token", "stale.shell.token"):
                    self.assertNotIn(secret, args)
                    self.assertNotIn(secret, result.stdout + result.stderr)

    def test_req_m2_002_apply_rejects_missing_malformed_or_public_credentials_before_docker(self):
        cases = [("D_SPACE_AUDIT_TOKEN=a.b.c\n", 0o600, "MISSING_SERVICE_TOKEN"),
                 (TOKEN_NAME + "=not-a-token\n", 0o600, "INVALID_TOKEN_ENV"),
                 (TOKEN_NAME + "=a.b.c\n", 0o644, "UNSAFE_SECRET_FILE")]
        for content, mode, error in cases:
            with self.subTest(error=error):
                self.token_file.write_text(content)
                self.token_file.chmod(mode)
                result = self.apply()
                self.assertNotEqual(0, result.returncode)
                self.assertIn(error, result.stderr)
                self.assertFalse(self.capture.exists())

    def test_req_m2_002_apply_can_explicitly_clear_a_revoked_m2_token(self):
        self.token_file.write_text(TOKEN_NAME + "=\n")
        result = self.apply()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("m2-room", json.loads(self.capture.read_text())["args"][-1])
        self.assertFalse(json.loads(self.capture.read_text())["leaked"])

    def test_req_m2_002_apply_keeps_production_approval_boundary(self):
        result = self.apply("prod")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("PRODUCTION_APPROVAL_REQUIRED", result.stderr)
        self.assertFalse(self.capture.exists())

    def test_req_m2_002_apply_rejects_compose_files_for_another_environment(self):
        result = self.apply("test", "-f infra/compose/docker-compose.base.yml "
                            "-f infra/compose/docker-compose.dev.yml")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("INVALID_COMPOSE_CONFIG", result.stderr)
        self.assertFalse(self.capture.exists())


class M2ComposeTest(unittest.TestCase):
    def render(self, environment, supplied=None):
        with tempfile.TemporaryDirectory() as directory:
            env_file = Path(directory) / "fixture.env"
            env_file.write_text((ROOT / "infra/compose/.env.example").read_text()
                                + "\nPOSTGRES_DB_SUFFIX=" + environment + "\nIMAGE_TAG=v1.2.3\n"
                                + "".join(key + "=" + value + "\n" for key, value in (supplied or {}).items()))
            child = dict(os.environ)
            for key in (*URLS, TOKEN_NAME, "M1_M2_SERVICE_SUBJECT", "M2_DEMO_ROOM_ID", "M2_DEMO_APPROVER_ID",
                        "POSTGRES_DB_SUFFIX", "IMAGE_TAG"):
                child.pop(key, None)
            command = ["docker", "compose", "--env-file", str(env_file), "-p", "csp-" + environment,
                       "-f", str(ROOT / "infra/compose/docker-compose.base.yml"),
                       "-f", str(ROOT / ("infra/compose/docker-compose." + environment + ".yml")),
                       "config", "--format", "json"]
            result = subprocess.run(command, cwd=ROOT, env=child, capture_output=True, text=True, timeout=15)
            self.assertEqual(0, result.returncode, "Compose rendering failed; raw environment output suppressed")
            return json.loads(result.stdout)["services"]

    def test_req_m2_002_compose_defaults_route_to_services_and_keep_demo_disabled(self):
        for environment in ("dev", "test", "prod"):
            services = self.render(environment)
            expected = dict(URLS, **{TOKEN_NAME: "", "M2_DEMO_ROOM_ID": "0", "M2_DEMO_APPROVER_ID": "0"})
            for key, value in expected.items():
                with self.subTest(environment=environment, variable=key):
                    self.assertEqual(value, services["m2-room"]["environment"].get(key))
            self.assertEqual("", services["m1-seat"]["environment"].get("M1_M2_SERVICE_SUBJECT"))

    def test_req_m2_002_compose_injects_explicit_endpoints_identity_and_matching_room(self):
        supplied = {key: value.replace(":8080/", ":9090/") for key, value in URLS.items()}
        supplied.update({TOKEN_NAME: "m2.fixture.token", "M1_M2_SERVICE_SUBJECT": "901",
                         "M2_DEMO_ROOM_ID": "73001", "M2_DEMO_APPROVER_ID": "2048"})
        for environment in ("dev", "test", "prod"):
            services = self.render(environment, supplied)
            for key, value in supplied.items():
                if key != "M1_M2_SERVICE_SUBJECT":
                    with self.subTest(environment=environment, variable=key):
                        self.assertEqual(value, services["m2-room"]["environment"].get(key))
            self.assertEqual("901", services["m1-seat"]["environment"].get("M1_M2_SERVICE_SUBJECT"))
            self.assertEqual("73001", services["d-identity"]["environment"]["M2_DEMO_ROOM_ID"])
            for name, service in services.items():
                if name != "m2-room":
                    self.assertNotIn(TOKEN_NAME, service.get("environment", {}))

    def test_req_m2_002_env_init_documents_required_inputs_without_real_identity_defaults(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            (folder / ".env.example").write_text((ROOT / "infra/compose/.env.example").read_text())
            result = subprocess.run(["make", "-f", str(ROOT / "Makefile"), "COMPOSE_DIR=" + directory, "env-init"],
                                    cwd=ROOT, capture_output=True, text=True, timeout=10)
            self.assertEqual(0, result.returncode)
            for environment in ("dev", "test", "prod"):
                generated = values(folder / (".env." + environment))
                for key, expected in {TOKEN_NAME: "", "M1_M2_SERVICE_SUBJECT": "",
                                      "M2_DEMO_ROOM_ID": "0", "M2_DEMO_APPROVER_ID": "0"}.items():
                    with self.subTest(environment=environment, variable=key):
                        self.assertEqual(expected, generated.get(key))


if __name__ == "__main__":
    unittest.main()
