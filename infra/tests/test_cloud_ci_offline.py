"""REQ-P-014：真实 Make 适配受审测试路径，排除宿主遗留配置。"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]


class CloudCIOfflineTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.folder = Path(self.temporary.name)
        self.repo = self.folder / "repo"
        self.repo.mkdir()
        (self.repo / "scripts").mkdir()
        adapter = ROOT / "scripts/cloud-ci-test.py"
        if adapter.exists():
            shutil.copy2(adapter, self.repo / "scripts")
        shutil.copy2(ROOT / "scripts/cloud-tools.mk", self.repo / "scripts")
        (self.repo / "Makefile").write_text("PYTHON ?= python3\ninclude scripts/cloud-tools.mk\n")
        (self.repo / "scripts/cloud-runtime.py").write_text(
            "import json,os,sys\nfrom pathlib import Path\n"
            "Path(os.environ['CI_CAPTURE']).write_text(json.dumps({'args':sys.argv[1:],"
            "'env':{k:v for k,v in os.environ.items() if k in ('ENV','CLOUD','CLOUD_OFFLINE_TEST',"
            "'CLOUD_OFFLINE_ENV_FILE','CLOUD_OFFLINE_CONTEXTS','CLOUD_KEY_PROBE_IMAGE','CLOUD_WATCH_DEPLOY_FILE')}}))\n")
        for args in (["init", "-b", "develop"], ["config", "user.name", "CI Fixture"],
                     ["config", "user.email", "ci@example.invalid"], ["add", "."],
                     ["-c", "commit.gpgsign=false", "commit", "-m", "fixture"]):
            subprocess.run(["git", *args], cwd=self.repo, capture_output=True, check=True)
        self.sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.repo, text=True).strip()
        self.capture = self.folder / "capture.json"
        self.child = dict(os.environ, GITHUB_ACTIONS="true", GITHUB_EVENT_NAME="push",
                          GITHUB_REF="refs/heads/develop", GITHUB_SHA=self.sha, CI_CAPTURE=str(self.capture),
                          CLOUD_OFFLINE_TEST="yes", CLOUD_OFFLINE_ENV_FILE="/stale/prod/env",
                          CLOUD_OFFLINE_CONTEXTS='{"fake":"untrusted"}', CLOUD="0", ENV="dev",
                          CLOUD_WATCH_DEPLOY_FILE="/stale/prod/watch-deploy.json")
        for key in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "TEST_CLOUD_OFFLINE_ENABLED", "TEST_CLOUD_OFFLINE_ENV_FILE",
                    "TEST_CLOUD_WATCH_DEPLOY_FILE"):
            self.child.pop(key, None)

    def tearDown(self):
        self.temporary.cleanup()

    def invoke(self, **changes):
        return subprocess.run(["make", "cloud-deploy-test-ci", "PYTHON=" + sys.executable],
                              env=self.child | changes, cwd=self.repo, capture_output=True, text=True, timeout=10)

    def test_req_p_014_ci_adapter_selects_test_and_reviewed_offline_flags_without_stale_contexts(self):
        result = self.invoke(TEST_CLOUD_OFFLINE_ENABLED="true",
                             TEST_CLOUD_OFFLINE_ENV_FILE="/private/test/base-images.env")
        self.assertEqual(0, result.returncode, result.stderr)
        value = json.loads(self.capture.read_text())
        self.assertEqual(["deploy", "test"], value["args"])
        self.assertEqual("test", value["env"]["ENV"])
        self.assertEqual("1", value["env"]["CLOUD"])
        self.assertEqual("yes", value["env"]["CLOUD_OFFLINE_TEST"])
        self.assertEqual("/private/test/base-images.env", value["env"]["CLOUD_OFFLINE_ENV_FILE"])
        self.assertNotIn("CLOUD_OFFLINE_CONTEXTS", value["env"])
        self.capture.unlink()
        self.assertEqual(0, self.invoke().returncode)
        value = json.loads(self.capture.read_text())
        self.assertFalse(value["env"].get("CLOUD_OFFLINE_TEST"))
        self.assertFalse(value["env"].get("CLOUD_OFFLINE_ENV_FILE"))

    def test_req_p_014_main_push_uses_exact_checked_out_commit_and_test_runtime(self):
        subprocess.run(["git", "branch", "-m", "main"], cwd=self.repo,
                       capture_output=True, check=True)
        result = self.invoke(GITHUB_REF="refs/heads/main")
        self.assertEqual(0, result.returncode, result.stderr)
        value = json.loads(self.capture.read_text())
        self.assertEqual(["deploy", "test"], value["args"])
        self.assertEqual("test", value["env"]["ENV"])
        self.assertEqual("1", value["env"]["CLOUD"])

    def test_req_p_014_untrusted_event_commit_and_partial_offline_configuration_reject_before_runtime(self):
        for changes in ({"GITHUB_EVENT_NAME": "pull_request"}, {"GITHUB_REF": "refs/tags/v1.0.0"},
                        {"GITHUB_REF": "refs/heads/feature/unreviewed"},
                        {"GITHUB_SHA": "b" * 40}, {"GITHUB_ACTIONS": "false"},
                        {"TEST_CLOUD_OFFLINE_ENABLED": "true"},
                        {"TEST_CLOUD_OFFLINE_ENV_FILE": "/private/test/base-images.env"},
                        {"TEST_CLOUD_OFFLINE_ENABLED": "false", "TEST_CLOUD_OFFLINE_ENV_FILE": "/private/test/env"}):
            with self.subTest(fields=tuple(changes)):
                self.assertNotEqual(0, self.invoke(**changes).returncode)
                self.assertFalse(self.capture.exists())

    def test_req_p_014_snippet_maps_only_test_vars_and_existing_prod_has_no_offline_flags(self):
        path = ROOT / "infra/ci/cloud-deploy-test-step.yml"
        self.assertTrue(path.exists(), "standalone test deploy step missing")
        step = yaml.load(path.read_text(), Loader=yaml.BaseLoader)
        self.assertEqual("test", step["env"]["ENV"])
        for key in ("TEST_CLOUD_OFFLINE_ENABLED", "TEST_CLOUD_OFFLINE_ENV_FILE", "TEST_CLOUD_KEY_PROBE_IMAGE"):
            self.assertEqual("${{ vars." + key + " }}", step["env"][key])
        self.assertIn("cloud-deploy-test-ci", step["run"])
        jobs = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(), Loader=yaml.BaseLoader)["jobs"]
        production = json.dumps(jobs["deploy-prod"])
        self.assertNotIn("OFFLINE", production)

    def test_req_p_014_test_watch_registration_is_explicit_and_stale_host_registration_is_removed(self):
        result = self.invoke(TEST_CLOUD_WATCH_DEPLOY_FILE="/private/test/watch-deploy.json")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("/private/test/watch-deploy.json",
                         json.loads(self.capture.read_text())["env"]["CLOUD_WATCH_DEPLOY_FILE"])
        self.capture.unlink()
        self.assertEqual(0, self.invoke().returncode)
        self.assertFalse(json.loads(self.capture.read_text())["env"].get("CLOUD_WATCH_DEPLOY_FILE"))
        step = yaml.load((ROOT / "infra/ci/cloud-deploy-test-step.yml").read_text(), Loader=yaml.BaseLoader)
        self.assertEqual("${{ vars.TEST_CLOUD_WATCH_DEPLOY_FILE }}",
                         step["env"]["TEST_CLOUD_WATCH_DEPLOY_FILE"])
        jobs = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(), Loader=yaml.BaseLoader)["jobs"]
        self.assertNotIn("WATCH_DEPLOY", json.dumps(jobs["deploy-prod"]))


if __name__ == "__main__":
    unittest.main()
