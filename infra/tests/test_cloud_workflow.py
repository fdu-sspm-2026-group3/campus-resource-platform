"""REQ-P-014: inspect actual jobs; retain provenance and approval gates."""
from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]


class CloudWorkflowTest(unittest.TestCase):
    def test_req_p_014_cloud_runner_and_secret_configuration(self):
        jobs = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(), Loader=yaml.BaseLoader)["jobs"]
        for name, target, environment in (("deploy-test", "cloud-deploy-test", "test"),
                                          ("deploy-prod", "cloud-deploy-prod", "production")):
            job = jobs[name]
            self.assertEqual(["self-hosted", "Linux", "X64", "csp-cloud"], job["runs-on"])
            self.assertEqual(environment, job["environment"]["name"])
            self.assertIn("CLOUD_RUNNER_READY", job["if"])
            self.assertEqual("false", job["concurrency"]["cancel-in-progress"])
            steps = [s for s in job["steps"] if "make " + target in s.get("run", "")]
            self.assertEqual(1, len(steps))
            self.assertEqual("1", steps[0]["env"]["CLOUD"])
            for key in ("CLOUD_ENV_FILE", "CLOUD_TOKEN_ENV_FILE", "IDENTITY_KEY_DIRECTORY",
                        "IDENTITY_RECEIPT_KEY_DIRECTORY"):
                self.assertIn(key, steps[0]["env"])
        self.assertIn("publish-images", jobs["deploy-prod"]["needs"])
        self.assertIn("refs/tags/v", jobs["deploy-prod"]["if"])
        static = "\n".join(s.get("run", "") for s in jobs["static"]["steps"])
        self.assertIn("test-cloud", static)


if __name__ == "__main__":
    unittest.main()
