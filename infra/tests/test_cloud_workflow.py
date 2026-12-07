"""REQ-P-014：核验真实作业，保留来源和审批门禁。"""
from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]


class CloudWorkflowTest(unittest.TestCase):
    def test_req_p_014_main_push_deploy_test_after_quality_gate(self):
        workflow = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(), Loader=yaml.BaseLoader)
        job = workflow["jobs"]["deploy-test"]
        self.assertEqual("quality-gate", job["needs"])
        condition = job["if"]
        self.assertIn("github.event_name == 'push'", condition)
        self.assertIn("github.ref == 'refs/heads/main'", condition)
        self.assertNotIn("refs/heads/develop", condition)
        self.assertEqual(["main"], workflow["on"]["push"]["branches"])
        self.assertEqual(["main"], workflow["on"]["pull_request"]["branches"])
        self.assertNotIn("refs/tags/", condition)
        self.assertNotIn("pull_request", condition)

    def test_req_p_014_cloud_runner_and_secret_configuration(self):
        jobs = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(), Loader=yaml.BaseLoader)["jobs"]
        for name, target, environment in (("deploy-test", "cloud-deploy-test", "test"),
                                          ("deploy-prod", "cloud-deploy-prod", "production")):
            job = jobs[name]
            self.assertEqual(["self-hosted", "Linux", "X64", "csp-cloud"], job["runs-on"])
            self.assertEqual(environment, job["environment"]["name"])
            self.assertIn("CLOUD_RUNNER_READY", job["if"])
            self.assertEqual("false", job["concurrency"]["cancel-in-progress"])
            steps = [s for s in job["steps"] if target in s.get("run", "")]
            self.assertEqual(1, len(steps))
            self.assertEqual("1", steps[0]["env"]["CLOUD"])
            for key in ("CLOUD_ENV_FILE", "CLOUD_TOKEN_ENV_FILE", "IDENTITY_KEY_DIRECTORY",
                        "IDENTITY_RECEIPT_KEY_DIRECTORY"):
                self.assertIn(key, steps[0]["env"])
            if name == "deploy-test":
                self.assertIn("cloud-deploy-test-ci", steps[0]["run"])
                self.assertIn("ENV=test", steps[0]["run"])
                for key in ("TEST_CLOUD_OFFLINE_ENABLED", "TEST_CLOUD_OFFLINE_ENV_FILE",
                            "TEST_CLOUD_KEY_PROBE_IMAGE", "TEST_CLOUD_BUILD_LOG_FILE"):
                    self.assertEqual("${{ vars." + key + " }}", steps[0]["env"].get(key))
        self.assertIn("publish-images", jobs["deploy-prod"]["needs"])
        self.assertIn("refs/tags/v", jobs["deploy-prod"]["if"])
        static = "\n".join(s.get("run", "") for s in jobs["static"]["steps"])
        self.assertIn("test-cloud", static)


if __name__ == "__main__":
    unittest.main()
