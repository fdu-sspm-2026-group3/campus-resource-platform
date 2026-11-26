"""REQ-P-013: the actual Make graph gates all delivered behavior suites."""
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]


class CloseoutMakeTest(unittest.TestCase):
    def test_req_p_013_verify_graph_runs_delivered_closeout_behavior(self):
        result = subprocess.run(["make", "-n", "check"], cwd=ROOT, text=True,
                                capture_output=True, timeout=10)
        self.assertEqual(0, result.returncode)
        for script in ("notifications/notifications.test.mjs", "seat/space-management.test.mjs",
                       "operations/operations.test.mjs", "violations/violations.test.mjs",
                       "device/checkin-screen.test.mjs", "navigation-closeout.test.mjs",
                       "room/workflow.test.mjs", "room-booking/workflow.test.mjs",
                       "ticket/closeout.test.mjs", "identity.test.mjs", "config-initialize.test.mjs", "test_checkin_device",
                       "test_seat_closeout*.py", "test_approval*.py", "test_acceptance.py",
                       "test_scenarios.py", "test_checkin_http*.py", "services/d-notify/tools",
                       "test_seat_cloud_prepare.py", "notify/template-idempotency.test.mjs"):
            with self.subTest(script=script):
                self.assertIn(script, result.stdout)

    def test_req_p_013_ci_runs_isolated_resource_prepare_behavior(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        self.assertIn("test-seat-prepare-tools", workflow)


if __name__ == "__main__":
    unittest.main()
