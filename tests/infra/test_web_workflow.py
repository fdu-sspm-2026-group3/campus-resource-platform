"""Verify required web behavior actually gates CI instead of being advisory."""
from pathlib import Path
import shlex
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]


class WebWorkflowTest(unittest.TestCase):
    def test_req_p_013_all_web_behavior_suites_are_required_before_publication(self):
        jobs = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(),
                         Loader=yaml.BaseLoader)["jobs"]
        steps = jobs["build"]["steps"]
        commands = []
        for index, step in enumerate(steps):
            for line in step.get("run", "").splitlines():
                tokens = shlex.split(line)
                if tokens and tokens[0] == "make":
                    commands.append((index, step, set(tokens[1:])))
        for target in ("test-web-identity", "test-web-room-booking", "test-web-ticket",
                       "test-web-notifications", "test-web-space", "test-web-seat-operations",
                       "test-web-seat-violations", "test-web-checkin-screen", "test-web-navigation-closeout",
                       "test-web-account-experience", "test-web-gateway-errors"):
            with self.subTest(target=target):
                matches = [(index, step) for index, step, targets in commands if target in targets]
                self.assertEqual(1, len(matches), target + " must run exactly once in build")
                index, step = matches[0]
                self.assertNotIn("if", step)
                self.assertNotEqual("true", step.get("continue-on-error"))
                self.assertNotIn("||", step["run"])
                self.assertTrue(any("npm ci" in previous.get("run", "") for previous in steps[:index]))
        self.assertIn("build", jobs["quality-gate"]["needs"])
        self.assertIn("quality-gate", jobs["publish-images"]["needs"])
        self.assertIn("quality-gate", jobs["deploy-test"]["needs"])

    def test_req_p_014_real_gateway_faults_gate_publication(self):
        jobs = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(),
                         Loader=yaml.BaseLoader)["jobs"]
        steps = jobs["build"]["steps"]
        matches = [(index, step) for index, step in enumerate(steps)
                   if "make test-gateway-recovery test-web-dns" in step.get("run", "")]
        self.assertEqual(1, len(matches))
        index, step = matches[0]
        self.assertNotIn("if", step)
        self.assertNotEqual("true", step.get("continue-on-error"))
        self.assertTrue(any("docker build" in prior.get("run", "") and
                            "infra/docker/web.Dockerfile" in prior["run"] for prior in steps[:index]))


if __name__ == "__main__":
    unittest.main()
