"""REQ-P-013/014/015: real HTTP GETs, JSON readiness and credential isolation."""
from base64 import b64encode
import http.server
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
import yaml

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class RepoReadinessTest(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location("repo_readiness_test", ROOT / "scripts/cloud-repo-readiness.py")
        self.assertIsNotNone(spec)
        self.module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.module)
        self.responses = {}
        self.calls = []
        fixture = self
        class Api(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                fixture.calls.append(self.path)
                value = fixture.responses.get(self.path, (404, {"message": "private.fixture.token"}))
                status, body = value
                self.send_response(status)
                if status == 302:
                    self.send_header("Location", "http://127.0.0.1:1/leak")
                self.end_headers()
                self.wfile.write(json.dumps(body).encode())
            def do_POST(self):
                fixture.calls.append("UNAUTHORIZED_POST")
                self.send_response(405)
                self.end_headers()
            def log_message(self, *args):
                pass
        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Api)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.addCleanup(self.thread.join, 3)
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.base = "http://127.0.0.1:" + str(self.server.server_port)
        prefix = self.module.PREFIX
        self.responses[prefix] = (200, {"permissions": {"admin": True}})
        protection = {"required_status_checks": {"strict": True, "contexts": ["质量门禁"]},
                      "required_pull_request_reviews": {"required_approving_review_count": 1,
                        "dismiss_stale_reviews": True, "require_code_owner_reviews": True,
                        "require_last_push_approval": True, "bypass_pull_request_allowances": {}},
                      "enforce_admins": {"enabled": True}, "allow_force_pushes": {"enabled": False},
                      "allow_deletions": {"enabled": False}}
        for branch in ("main", "develop"):
            self.responses[prefix + "/branches/" + branch + "/protection"] = (200, protection)
        self.responses[prefix + "/contents/CODEOWNERS?ref=develop"] = (200, {
            "encoding": "base64", "content": b64encode(b"* @real-owner\n").decode()})
        workflow = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(), Loader=yaml.BaseLoader)
        # The integration branch already uses this adapter; this worktree's workflow is older.
        self.test_step = next(step for step in workflow["jobs"]["deploy-test"]["steps"]
                              if "cloud-deploy-test" in step.get("run", ""))
        self.test_step["env"].update(ENV="test", CLOUD="1")
        self.test_step["run"] = "make -f Makefile -f scripts/cloud-tools.mk cloud-deploy-test-ci ENV=test CLOUD=1"
        self.workflow_fixture = workflow
        self.responses[prefix + "/contents/.github/workflows/ci.yml?ref=develop"] = (200, {
            "encoding": "base64", "content": b64encode(yaml.safe_dump(workflow).encode()).decode()})
        self.responses[prefix + "/contents/.github/workflows/ci.yml?ref=main"] = self.responses[
            prefix + "/contents/.github/workflows/ci.yml?ref=develop"]
        self.responses[prefix + "/actions/runners?per_page=100&page=1"] = (200, {"runners": [
            {"status": "online", "labels": [{"name": name} for name in ("self-hosted", "Linux", "X64", "csp-cloud")]}]})
        variables = {name: "/private/fixture" for name in self.module.TEST_PATHS | self.module.PROD_PATHS}
        variables.update(CLOUD_RUNNER_READY="true", TEST_CLOUD_OFFLINE_ENABLED="true",
                         TEST_CLOUD_OFFLINE_ENV_FILE="/private/test/offline.env")
        self.responses[prefix + "/actions/variables?per_page=30&page=1"] = (200, {
            "variables": [{"name": name, "value": value} for name, value in variables.items()]})
        for name in ("test", "production"):
            self.responses[prefix + "/environments/" + name + "/variables?per_page=30&page=1"] = (200, {"variables": []})
        self.responses[prefix + "/environments/test"] = (200, {"protection_rules": []})
        self.responses[prefix + "/environments/production"] = (200, {
            "protection_rules": [{"type": "required_reviewers", "prevent_self_review": True,
                                 "reviewers": [{"reviewer": {"id": 1}}]}],
            "can_admins_bypass": False,
            "deployment_branch_policy": {"protected_branches": False, "custom_branch_policies": True}})
        self.responses[prefix + "/environments/production/deployment-branch-policies?per_page=100&page=1"] = (200, {
            "branch_policies": [{"name": "v*", "type": "tag"}]})

    def inspect(self):
        with patch.object(self.module, "API_BASE", self.base):
            return self.module.inspect(self.module.Api("private.fixture.token"))

    def test_req_p_014_ready_requires_every_policy_and_requests_are_get_only(self):
        value = self.inspect()
        self.assertTrue(value["repoReady"])
        self.assertEqual(1, value["schemaVersion"])
        self.assertTrue(self.calls)
        self.assertFalse(any("UNAUTHORIZED" in path for path in self.calls))
        self.assertNotIn("private.fixture.token", json.dumps(value))
        self.assertNotIn("/private/fixture", json.dumps(value))
        self.assertEqual("ready", value["checks"]["workflow"]["state"])

    def test_req_p_013_missing_review_policy_and_placeholder_owners_block(self):
        prefix = self.module.PREFIX
        protection = self.responses[prefix + "/branches/main/protection"][1]
        protection["required_pull_request_reviews"]["require_last_push_approval"] = False
        self.responses[prefix + "/contents/CODEOWNERS?ref=develop"][1]["content"] = b64encode(
            b"* @csp/all\n").decode()
        value = self.inspect()
        self.assertFalse(value["repoReady"])
        self.assertEqual("blocked", value["checks"]["mainProtection"]["state"])
        self.assertEqual("blocked", value["checks"]["codeowners"]["state"])

    def test_req_p_015_no_reviewers_self_review_bypass_or_branch_policy_block_production(self):
        prefix = self.module.PREFIX
        environment = self.responses[prefix + "/environments/production"][1]
        for change in ({"can_admins_bypass": True}, {"protection_rules": []},
                       {"protection_rules": [{"type": "required_reviewers", "prevent_self_review": False,
                                              "reviewers": [{"reviewer": {"id": 1}}]}]}):
            self.responses[prefix + "/environments/production"] = (200, environment | change)
            self.assertEqual("blocked", self.inspect()["checks"]["productionApproval"]["state"])
        self.responses[prefix + "/environments/production"] = (200, environment)
        self.responses[prefix + "/environments/production/deployment-branch-policies?per_page=100&page=1"] = (
            200, {"branch_policies": [{"name": "*", "type": "branch"}]})
        self.assertEqual("blocked", self.inspect()["checks"]["productionTags"]["state"])

    def test_req_p_014_api_denial_redirect_and_offline_missing_are_not_ready(self):
        prefix = self.module.PREFIX
        for status in (401, 403, 404, 302):
            self.responses[prefix + "/actions/runners?per_page=100&page=1"] = (status, {"message": "private.fixture.token"})
            value = self.inspect()
            self.assertEqual("unknown", value["checks"]["runner"]["state"])
            self.assertNotIn("private.fixture.token", json.dumps(value))
        self.responses[prefix + "/actions/variables?per_page=30&page=1"][1]["variables"] = [
            {"name": "CLOUD_RUNNER_READY", "value": "true"}]
        self.assertEqual("blocked", self.inspect()["checks"]["testVariables"]["state"])

    def test_req_p_014_environment_cannot_enable_repository_job_condition(self):
        prefix = self.module.PREFIX
        rows = self.responses[prefix + "/actions/variables?per_page=30&page=1"][1]["variables"]
        rows[:] = [row for row in rows if row["name"] != "CLOUD_RUNNER_READY"]
        for environment in ("test", "production"):
            self.responses[prefix + "/environments/" + environment + "/variables?per_page=30&page=1"] = (
                200, {"variables": [{"name": "CLOUD_RUNNER_READY", "value": "true"}]})
        value = self.inspect()
        self.assertEqual("blocked", value["checks"]["testVariables"]["state"])
        self.assertEqual("blocked", value["checks"]["productionVariables"]["state"])

    def test_req_p_014_wrong_test_environment_and_malformed_response_are_not_ready(self):
        prefix = self.module.PREFIX
        self.test_step["env"]["ENV"] = "dev"
        self.responses[prefix + "/contents/.github/workflows/ci.yml?ref=develop"] = (200, {
            "encoding": "base64", "content": b64encode(yaml.safe_dump(self.workflow_fixture).encode()).decode()})
        self.assertEqual("blocked", self.inspect()["checks"]["workflow"]["state"])
        self.responses[prefix + "/actions/runners?per_page=100&page=1"] = (200, {"runners": [None]})
        self.assertEqual("unknown", self.inspect()["checks"]["runner"]["state"])

    def test_req_p_014_variable_pagination_reads_later_page_and_rejects_truncation(self):
        prefix = self.module.PREFIX
        path = prefix + "/actions/variables"
        first = path + "?per_page=30&page=1"
        second = path + "?per_page=30&page=2"
        original = self.responses[first]
        self.responses[first] = (200, {"variables": [
            {"name": "UNUSED_" + str(index), "value": ""} for index in range(30)]})
        self.responses[second] = original
        self.assertEqual("ready", self.inspect()["checks"]["testVariables"]["state"])
        self.assertIn(second, self.calls)
        for page in range(1, 11):
            self.responses[path + "?per_page=30&page=" + str(page)] = self.responses[first]
        value = self.inspect()
        self.assertEqual("unknown", value["checks"]["testVariables"]["state"])
        self.assertEqual("GITHUB_PAGE_LIMIT", value["checks"]["testVariables"]["code"])

    def test_req_p_013_parent_make_directory_output_does_not_pollute_readiness_json(self):
        if os.getenv("CLOUD_REPO_PARENT_PROBE") == "1":
            self.assertEqual("test", os.environ["ENV"])
            self.assertIn("w", os.environ["MAKEFLAGS"].split()[0])
            return
        child = dict(os.environ, CLOUD_REPO_PARENT_PROBE="1")
        for name in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "MAKEOVERRIDES"):
            child.pop(name, None)
        result = subprocess.run(["make", "--print-directory", "test-cloud-repo-readiness",
                                 "ENV=test", "PYTHON=" + sys.executable],
                                cwd=ROOT, env=child, capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("Ran 9 tests", result.stderr)
        self.assertIn("\nOK\n", result.stderr)

    def test_req_p_013_make_without_auth_and_private_token_file_never_echo_secret(self):
        child = {key: value for key, value in os.environ.items() if key not in ("GH_TOKEN", "GITHUB_TOKEN")}
        # This fixture models a fresh CLI call; recursive Make logging must not enter its JSON.
        for name in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "MAKEOVERRIDES"):
            child.pop(name, None)
        child["CLOUD_REPO_TOKEN_FILE"] = ""
        result = subprocess.run(["make", "--no-print-directory", "cloud-repo-readiness",
                                 "PYTHON=" + sys.executable],
                                cwd=ROOT, env=child, capture_output=True, text=True, timeout=5)
        self.assertNotEqual(0, result.returncode)
        data = json.loads(result.stdout)
        self.assertFalse(data["repoReady"])
        self.assertEqual("GITHUB_AUTH_REQUIRED", data["code"])
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "token"
            path.write_text("private.fixture.token")
            path.chmod(0o644)
            with patch.dict(os.environ, child | {"CLOUD_REPO_TOKEN_FILE": str(path)}, clear=True):
                with self.assertRaises(Exception):
                    self.module.token()
            path.chmod(0o600)
            with patch.dict(os.environ, child | {"CLOUD_REPO_TOKEN_FILE": str(path)}, clear=True):
                self.assertEqual("private.fixture.token", self.module.token())


if __name__ == "__main__":
    unittest.main()
