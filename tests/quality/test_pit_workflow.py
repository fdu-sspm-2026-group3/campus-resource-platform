"""REQ-P-026：工作流必须调用固定抽样并保留失败报告。"""
from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]


class PitWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.workflow = yaml.safe_load((ROOT / ".github/workflows/ci.yml").read_text())
        self.job = self.workflow["jobs"]["mutation"]

    def test_req_p_026_matrix_covers_seven_verified_partitions_without_early_cancel(self):
        strategy = self.job["strategy"]
        self.assertEqual(set(strategy["matrix"]["stage"]), {
            "m3", "identity", "m1-followup", "m2-rule", "m2-writer-followup",
            "m2-nodes", "notify-followup"})
        self.assertFalse(strategy["fail-fast"])
        self.assertEqual(strategy["max-parallel"], 2)
        self.assertTrue(self.job["continue-on-error"])
        self.assertLessEqual(self.job["timeout-minutes"], 35)

    def test_req_p_026_calls_make_with_budget_and_uploads_external_evidence_on_failure(self):
        steps = self.job["steps"]
        self.assertTrue(any(step.get("uses", "").startswith("actions/setup-python@") for step in steps))
        run = next(step for step in steps if "core-pit" in step.get("run", ""))
        self.assertIn("make -f Makefile -f tests/quality/core-pit.mk core-pit", run["run"])
        self.assertEqual(run["env"]["PIT_STAGE"], "${{ matrix.stage }}")
        self.assertEqual(run["env"]["PIT_PREPARE_BUDGET_SECONDS"], "600")
        self.assertEqual(run["env"]["PIT_BUDGET_SECONDS"], "900")
        upload = next(step for step in steps if step.get("uses", "").startswith("actions/upload-artifact@"))
        self.assertEqual(upload["if"], "always()")
        self.assertIn("${{ matrix.stage }}", upload["with"]["name"])
        self.assertIn("${{ runner.temp }}", upload["with"]["path"])
        self.assertNotEqual(upload["with"]["if-no-files-found"], "ignore")

    def test_req_p_026_runs_main_and_manual_without_a_variable_enabling_old_entrypoint(self):
        condition = self.job["if"]
        self.assertIn("github.event_name == 'workflow_dispatch'", condition)
        self.assertIn("github.ref == 'refs/heads/main'", condition)
        self.assertNotIn("ENABLE_MUTATION", condition)
        triggers = self.workflow.get("on", self.workflow.get(True))
        self.assertIn("workflow_dispatch", triggers)
        for name in ("deploy-test", "publish-images", "deploy-prod"):
            self.assertNotIn("mutation", self.workflow["jobs"][name].get("needs", []))


if __name__ == "__main__":
    unittest.main()
