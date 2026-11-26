"""Client transport/secret-file tests; this stub is not an identity business implementation."""
import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
CLIENT = ROOT / "scripts/identity_credentials.py"


def token(subject, service, ttl):
    def part(value):
        return base64.urlsafe_b64encode(json.dumps(value).encode()).decode().rstrip("=")
    return ".".join([part({"alg": "RS256"}), part({
        "sub": str(subject), "service": service, "exp": int(time.time()) + ttl,
        "jti": str(uuid.uuid4())}), "test-signature"])


class TransportStub(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass  # Never echo the request/headers; test secrets remain in memory.

    def reply(self, status, value=None):
        body = b"" if value is None else json.dumps(value).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        state = self.server.state
        data = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))))
        path = self.path.rsplit("/", 1)[-1]
        key = self.headers.get("Idempotency-Key")
        state["requests"].append((path, key, data))
        if path == "login":
            if data["username"] == "admin.fixture":
                self.reply(200, {"accessToken": token(2, None, 3600), "expiresIn": 3600, "user": {"id": 2}})
            elif state["service_failures"]:
                state["service_failures"] -= 1
                self.reply(503, {"code": "UPSTREAM_UNAVAILABLE"})
            elif state["deny_login"]:
                self.reply(401, {"code": "BAD_CREDENTIALS"})
            else:
                subject = 999 if state["bad_subject"] else 101
                issued = token(subject, state.get("service", "m1-seat"), state["ttl"])
                state["service_tokens"].append(issued)
                self.reply(200, {"accessToken": issued, "expiresIn": state["ttl"], "user": {"id": subject}})
        elif path == "service-accounts":
            if state["issue_failures"]:
                state["issue_failures"] -= 1
                self.reply(503, {"code": "UPSTREAM_UNAVAILABLE"})
            else:
                state["issue_successes"] += 1
                self.reply(201, {"id": 101, "username": data["username"],
                                 "service": data["service"], "permissions": data["permissions"]})
        else:
            self.reply(404, {"code": "RESOURCE_NOT_FOUND"})

    def do_DELETE(self):
        self.server.state["revokes"].append(self.headers.get("Idempotency-Key"))
        self.reply(204)


class IdentityCredentialsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.folder = Path(self.directory.name)
        self.admin = self.folder / "admin.json"
        self.admin.write_text(json.dumps({"username": "admin.fixture", "password": "admin-fixture-password"}))
        self.admin.chmod(0o600)
        self.credentials = self.folder / "m1.json"
        self.tokens = self.folder / "m1.token.json"
        self.env_file = self.folder / "m1.token.env"
        self.state = {"requests": [], "revokes": [], "issue_failures": 0, "issue_successes": 0,
                      "bad_subject": False, "deny_login": False, "ttl": 3600, "service_tokens": [], "service_failures": 0}
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), TransportStub)
        self.server.state = self.state
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.environment = dict(os.environ, IDENTITY_BASE_URL=(
            "http://127.0.0.1:" + str(self.server.server_port) + "/api/d/identity/v1"),
            IDENTITY_ENV="dev", IDENTITY_ADMIN_FILE=str(self.admin),
            IDENTITY_CREDENTIALS_FILE=str(self.credentials), IDENTITY_TOKEN_FILE=str(self.tokens),
            IDENTITY_TOKEN_ENV_FILE=str(self.env_file), IDENTITY_USERNAME="client.fixture",
            IDENTITY_SERVICE="m1-seat", IDENTITY_GRANTS="AUDIT_SUBMIT", IDENTITY_APPLY="0",
            IDENTITY_WATCH_CYCLES="2")

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
        self.directory.cleanup()

    def run_client(self, operation, **changes):
        environment = dict(self.environment, **changes)
        return subprocess.run([sys.executable, "-B", str(CLIENT), operation], cwd=ROOT,
                              env=environment, capture_output=True, text=True, timeout=15)

    def issue(self):
        result = self.run_client("issue")
        self.assertEqual(0, result.returncode, "client issue did not succeed")
        data = json.loads(self.credentials.read_text())
        self.assertEqual("active", data["stage"])
        self.assertEqual(101, data["id"])
        self.assertFalse(data["password"] in result.stdout + result.stderr)
        return data

    def test_req_d_004_pending_issue_retries_same_key_and_body_without_overwriting_intent(self):
        self.state["issue_failures"] = 3
        failed = self.run_client("issue")
        self.assertNotEqual(0, failed.returncode)
        pending = json.loads(self.credentials.read_text())
        self.assertEqual("pending", pending["stage"])
        self.issue()
        requests = [(key, body) for path, key, body in self.state["requests"] if path == "service-accounts"]
        self.assertEqual(4, len(requests))
        self.assertEqual(1, len({key for key, _ in requests}))
        self.assertTrue(all(body == requests[0][1] for _, body in requests))
        self.assertEqual(1, self.state["issue_successes"])
        self.assertEqual(0o600, self.credentials.stat().st_mode & 0o777)

    def test_req_d_004_concurrent_local_issue_creates_one_remote_intent(self):
        command = [sys.executable, "-B", str(CLIENT), "issue"]
        first = subprocess.Popen(command, cwd=ROOT, env=self.environment, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        second = subprocess.Popen(command, cwd=ROOT, env=self.environment, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        first.communicate(timeout=15)
        second.communicate(timeout=15)
        self.assertEqual(0, first.returncode)
        self.assertEqual(0, second.returncode)
        self.assertEqual(1, self.state["issue_successes"])

    def test_req_d_002_renew_uses_new_login_keys_and_private_atomic_outputs(self):
        data = self.issue()
        self.assertEqual(0, self.run_client("renew").returncode)
        first = self.tokens.read_bytes()
        self.assertEqual(0, self.run_client("renew").returncode)
        self.assertFalse(first == self.tokens.read_bytes())
        requests = [(key, body) for path, key, body in self.state["requests"]
                    if path == "login" and body["username"] == data["username"]]
        self.assertEqual(2, len(requests))
        self.assertEqual(2, len({key for key, _ in requests}))
        self.assertEqual(0o600, self.tokens.stat().st_mode & 0o777)
        self.assertEqual(0o600, self.env_file.stat().st_mode & 0o777)
        self.assertTrue(self.env_file.read_text().startswith("D_IDENTITY_AUDIT_TOKEN="))

    def test_req_d_002_wrong_subject_and_authentication_failure_preserve_previous_token(self):
        self.issue()
        self.assertEqual(0, self.run_client("renew").returncode)
        before = self.tokens.read_bytes(), self.env_file.read_bytes()
        self.state["bad_subject"] = True
        self.assertNotEqual(0, self.run_client("renew").returncode)
        self.assertTrue(before == (self.tokens.read_bytes(), self.env_file.read_bytes()))
        self.state["bad_subject"], self.state["deny_login"] = False, True
        self.assertNotEqual(0, self.run_client("renew").returncode)
        self.assertTrue(before == (self.tokens.read_bytes(), self.env_file.read_bytes()))

    def test_req_d_002_insecure_files_and_cross_environment_are_rejected_before_network(self):
        self.issue()
        before = len(self.state["requests"])
        self.credentials.chmod(0o644)
        result = self.run_client("renew")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UNSAFE_SECRET_FILE", result.stderr)
        self.credentials.chmod(0o600)
        self.assertNotEqual(0, self.run_client("renew", IDENTITY_ENV="test").returncode)
        self.assertEqual(before, len(self.state["requests"]))

    def test_req_d_002_admin_input_cannot_be_reused_as_a_token_output(self):
        self.issue()
        before = self.admin.read_bytes()
        count = len(self.state["requests"])
        result = self.run_client("renew", IDENTITY_TOKEN_FILE=str(self.admin))
        self.assertNotEqual(0, result.returncode)
        self.assertTrue(before == self.admin.read_bytes())
        self.assertEqual(count, len(self.state["requests"]))

    def test_req_d_002_symlink_and_git_directory_are_rejected_before_network(self):
        self.issue()
        original = self.folder / "original.json"
        self.credentials.rename(original)
        self.credentials.symlink_to(original)
        count = len(self.state["requests"])
        result = self.run_client("renew")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UNSAFE_SECRET_FILE", result.stderr)
        inside = ROOT / "tmp" / ("client-secret-" + uuid.uuid4().hex + ".json")
        result = self.run_client("issue", IDENTITY_CREDENTIALS_FILE=str(inside))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UNSAFE_SECRET_FILE", result.stderr)
        self.assertFalse(inside.exists())
        self.assertEqual(count, len(self.state["requests"]))

    def test_req_d_002_shared_token_overlay_keeps_the_other_consumer(self):
        self.issue()
        self.env_file.write_text("D_SPACE_AUDIT_TOKEN=other.fixture.token\n")
        self.env_file.chmod(0o600)
        self.assertEqual(0, self.run_client("renew").returncode)
        self.assertTrue("D_SPACE_AUDIT_TOKEN=other.fixture.token\n" in self.env_file.read_text())
        self.assertEqual(0, self.run_client("revoke").returncode)
        self.assertEqual("D_IDENTITY_AUDIT_TOKEN=\nD_NOTIFY_M1_TOKEN=\n"
                         "D_SPACE_AUDIT_TOKEN=other.fixture.token\nM1_CHECKIN_CONFIG_TOKEN=\n",
                         self.env_file.read_text())

    def test_req_d_002_imports_downloaded_service_credentials_after_real_login(self):
        original = self.issue()
        source = self.folder / "download.json"
        source.write_text(json.dumps({key: original[key] for key in
                                      ("id", "username", "password", "service", "permissions")}))
        source.chmod(0o600)
        before = source.read_bytes()
        imported = self.folder / "imported.json"
        result = self.run_client("import", IDENTITY_SOURCE_FILE=str(source),
                                 IDENTITY_CREDENTIALS_FILE=str(imported))
        self.assertEqual(0, result.returncode)
        data = json.loads(imported.read_text())
        self.assertEqual("active", data["stage"])
        self.assertEqual("dev", data["environment"])
        self.assertEqual(101, data["id"])
        self.assertTrue(before == source.read_bytes())
        self.assertEqual(0o600, imported.stat().st_mode & 0o777)

    def test_req_d_002_import_rejects_wrong_subject_without_writing_credentials(self):
        original = self.issue()
        source = self.folder / "download.json"
        source.write_text(json.dumps({key: original[key] for key in
                                      ("id", "username", "password", "service", "permissions")}))
        source.chmod(0o600)
        imported = self.folder / "imported.json"
        self.state["bad_subject"] = True
        result = self.run_client("import", IDENTITY_SOURCE_FILE=str(source),
                                 IDENTITY_CREDENTIALS_FILE=str(imported))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("SUBJECT_MISMATCH", result.stderr)
        self.assertFalse(imported.exists())

    def test_req_d_002_make_selected_environment_overrides_a_stale_parent_environment(self):
        self.issue()
        before = len(self.state["requests"])
        result = subprocess.run(["make", "identity-service-renew", "ENV=test"], cwd=ROOT,
                                env=self.environment, capture_output=True, text=True, timeout=10)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("ENVIRONMENT_MISMATCH", result.stderr)
        self.assertEqual(before, len(self.state["requests"]))

    def test_req_d_002_nested_make_apply_preserves_environment_runtime_override(self):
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
        normal_env = self.folder / "base.env"
        normal_env.write_text("POSTGRES_DB_SUFFIX=dev\n")
        files = ("-f infra/compose/docker-compose.base.yml -f infra/compose/docker-compose.dev.yml"
                 + " -f " + str(override))
        environment = dict(self.environment, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                           CAPTURE_DOCKER=str(capture), COMPOSE_FILES=files, ENV_FILE=str(normal_env))
        result = subprocess.run(["make", "identity-service-renew", "ENV=dev", "IDENTITY_APPLY=1"],
                                cwd=ROOT, env=environment, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode)
        args = json.loads(capture.read_text())
        self.assertIn(str(override), args)
        self.assertIn(str(normal_env), args)

    def test_req_d_002_remote_plain_http_is_rejected_without_transmitting_credentials(self):
        result = self.run_client("issue", IDENTITY_BASE_URL="http://example.com/api/d/identity/v1")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UNSAFE_ENDPOINT", result.stderr)
        self.assertEqual(0, len(self.state["requests"]))

    def test_req_d_002_foreground_watch_renews_before_short_token_expires(self):
        self.issue()
        self.state["ttl"] = 3
        result = self.run_client("watch")
        self.assertEqual(0, result.returncode)
        self.assertEqual(2, len(self.state["service_tokens"]))
        self.assertFalse(self.state["service_tokens"][0] == self.state["service_tokens"][1])
        token_data = json.loads(self.tokens.read_text())
        self.assertGreater(token_data["expiresAt"], time.time())

    def test_req_d_002_watch_keeps_previous_files_during_outage_and_recovers(self):
        self.issue()
        self.state["ttl"] = 3
        self.assertEqual(0, self.run_client("renew").returncode)
        before = self.tokens.read_bytes(), self.env_file.read_bytes()
        self.state["service_failures"] = 3
        process = subprocess.Popen([sys.executable, "-B", str(CLIENT), "watch"], cwd=ROOT,
                                   env=self.environment, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try:
            deadline = time.monotonic() + 4
            while self.state["service_failures"] and time.monotonic() < deadline:
                time.sleep(.01)
            self.assertEqual(0, self.state["service_failures"])
            self.assertTrue(before == (self.tokens.read_bytes(), self.env_file.read_bytes()))
            process.communicate(timeout=12)
            self.assertEqual(0, process.returncode)
            self.assertFalse(before[0] == self.tokens.read_bytes())
            self.assertGreater(json.loads(self.tokens.read_text())["expiresAt"], time.time())
        finally:
            if process.poll() is None:
                process.terminate()
                process.communicate(timeout=2)

    def test_req_d_004_revocation_removes_local_live_secrets_and_replays_its_key(self):
        self.issue()
        self.assertEqual(0, self.run_client("renew").returncode)
        self.assertEqual(0, self.run_client("revoke").returncode)
        self.assertEqual(0, self.run_client("revoke").returncode)
        data = json.loads(self.credentials.read_text())
        self.assertEqual("revoked", data["stage"])
        self.assertNotIn("password", data)
        self.assertNotIn("accessToken", json.loads(self.tokens.read_text()))
        self.assertEqual("D_IDENTITY_AUDIT_TOKEN=\nD_NOTIFY_M1_TOKEN=\nM1_CHECKIN_CONFIG_TOKEN=\n",
                         self.env_file.read_text())
        self.assertEqual(1, len(set(self.state["revokes"])))
        self.assertNotEqual(0, self.run_client("renew").returncode)


    def test_req_d_005_renew_publishes_config_and_audit_together_and_revokes_both(self):
        self.issue()
        self.env_file.write_text("D_SPACE_AUDIT_TOKEN=other.fixture.token\n")
        self.env_file.chmod(0o600)
        self.assertEqual(0, self.run_client("renew").returncode)
        values = dict(line.split("=", 1) for line in self.env_file.read_text().splitlines())
        self.assertEqual({"D_IDENTITY_AUDIT_TOKEN", "M1_CHECKIN_CONFIG_TOKEN", "D_NOTIFY_M1_TOKEN",
                          "D_SPACE_AUDIT_TOKEN"}, set(values))
        issued = json.loads(self.tokens.read_text())["accessToken"]
        self.assertTrue(values["D_IDENTITY_AUDIT_TOKEN"] == values["M1_CHECKIN_CONFIG_TOKEN"] == issued)
        self.assertEqual(issued, values["D_NOTIFY_M1_TOKEN"])
        self.assertEqual("other.fixture.token", values["D_SPACE_AUDIT_TOKEN"])
        self.assertEqual(0, self.run_client("revoke").returncode)
        values = dict(line.split("=", 1) for line in self.env_file.read_text().splitlines())
        self.assertEqual("", values["D_IDENTITY_AUDIT_TOKEN"])
        self.assertEqual("", values["M1_CHECKIN_CONFIG_TOKEN"])
        self.assertEqual("", values["D_NOTIFY_M1_TOKEN"])
        self.assertEqual("other.fixture.token", values["D_SPACE_AUDIT_TOKEN"])

    def test_req_x_006_m2_and_m3_renew_and_revoke_their_business_slots(self):
        for service, names in (
                ("m2-room", {"M2_SERVICE_TOKEN"}),
                ("m3-ticket", {"M3_SERVICE_TOKEN", "D_NOTIFY_M3_TOKEN", "M3_IDENTITY_SERVICE_TOKEN"})):
            with self.subTest(service=service):
                for path in (self.credentials, self.tokens, self.env_file):
                    if path.exists():
                        path.unlink()
                self.environment["IDENTITY_SERVICE"] = service
                self.state["service"] = service
                self.issue()
                self.assertEqual(0, self.run_client("renew").returncode)
                values = dict(line.split("=", 1) for line in self.env_file.read_text().splitlines())
                self.assertEqual(names, set(values))
                self.assertEqual({json.loads(self.tokens.read_text())["accessToken"]}, set(values.values()))
                self.assertEqual(0, self.run_client("revoke").returncode)
                values = dict(line.split("=", 1) for line in self.env_file.read_text().splitlines())
                self.assertEqual(names, set(values))
                self.assertEqual({""}, set(values.values()))


if __name__ == "__main__":
    unittest.main()
