"""REQ-P-014: ordinary host rejects root provisioning before invoking system mutations."""
import os
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]


class OperatorBoundaryTest(unittest.TestCase):
    def test_req_p_014_prepare_and_transfer_require_explicit_root_context(self):
        for target in ("cloud-operator-prepare", "cloud-state-transfer"):
            result = subprocess.run(["make", "-f", "Makefile", "-f", "scripts/cloud-tools.mk", target,
                                     "CLOUD_OPERATOR_USER=csp-runner", "CLOUD_STATE_TRANSFER_USER=csp-runner"],
                                    cwd=ROOT, capture_output=True, text=True, timeout=5)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("CLOUD_OPERATOR_ROOT_REQUIRED", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
