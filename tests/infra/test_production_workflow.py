"""Check the actual CI job dependency, permissions and immutable-manifest wiring."""
from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]


class WorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jobs = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(), Loader=yaml.BaseLoader)["jobs"]

    def test_req_p_032_release_images_publish_only_after_tag_quality_gate(self):
        job = self.jobs.get("publish-images", {})
        self.assertEqual("发布标签镜像", job.get("name"))
        self.assertIn("quality-gate", job.get("needs", []))
        self.assertIn("refs/tags/v", job.get("if", ""))
        self.assertEqual("write", job.get("permissions", {}).get("packages"))
        self.assertEqual("read", job.get("permissions", {}).get("actions"))
        commands = "\n".join(step.get("run", "") for step in job.get("steps", []))
        self.assertIn("make publish-release-images", commands)
        checkout = [s for s in job["steps"] if s.get("uses", "").startswith("actions/checkout@")]
        self.assertEqual("0", checkout[0].get("with", {}).get("fetch-depth"))

    def test_req_p_032_publication_checks_out_commit_without_rewriting_annotated_tag(self):
        checkout = next(s for s in self.jobs["publish-images"]["steps"]
                        if s.get("uses", "").startswith("actions/checkout@"))
        self.assertEqual("${{ github.sha }}", checkout["with"].get("ref"))

    def test_req_p_032_release_manifest_upload_failure_blocks_publication(self):
        job = self.jobs.get("publish-images", {})
        uploads = [s for s in job.get("steps", []) if s.get("uses", "").startswith("actions/upload-artifact@")]
        self.assertEqual(1, len(uploads))
        upload = uploads[0]
        self.assertNotEqual("true", upload.get("continue-on-error"))
        self.assertEqual("error", upload["with"].get("if-no-files-found"))
        self.assertTrue(upload["with"]["name"].startswith("csp-release-"))
        self.assertIn("release-manifest.json", upload["with"]["path"])

    def test_req_p_032_cloud_static_gate_runs_environment_credentials_and_production_regressions(self):
        commands = "\n".join(step.get("run", "") for step in self.jobs["static"]["steps"])
        for target in ("test-compose-isolation", "test-identity-tools", "test-production"):
            self.assertIn(target, commands)

    def test_req_p_032_prod_deployment_keeps_approval_and_uses_published_run(self):
        job = self.jobs["deploy-prod"]
        self.assertIn("vars.PRODUCTION_RELEASE_PROVIDER == 'github'", job["if"])
        self.assertIn("publish-images", job["needs"])
        self.assertEqual("production", job["environment"]["name"])
        self.assertEqual("read", job.get("permissions", {}).get("packages"))
        steps = [s for s in job["steps"] if "make deploy-prod" in s.get("run", "")]
        self.assertEqual(1, len(steps))
        environment = steps[0].get("env", {})
        self.assertIn("VERSION", environment)
        self.assertIn("RELEASE_RUN_ID", environment)
        self.assertIn("GITHUB_TOKEN", environment)
        self.assertIn("identity-receipt-key.yml", environment.get("COMPOSE_FILES", ""))


if __name__ == "__main__":
    unittest.main()
