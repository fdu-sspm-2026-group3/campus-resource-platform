"""REQ-X-013: invoke the real independent .mk suite and opt-in runtime wiring."""
from pathlib import Path
import subprocess
import tempfile
import unittest
from test_diff import ROOT


class MakeEntrypointTest(unittest.TestCase):
    def test_req_x_013_make_include_adds_static_diff_and_runtime_only_with_plan(self):
        # Make --just-print avoids network calls while executing the actual graph.
        mk = ROOT / "scripts/contracts/schema-tools.mk"
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / "Makefile"
            target.write_text(f"include {mk}\nct:\n\t@echo original-runtime\n")
            for plan in ("", "/private/plan.json"):
                result = subprocess.run(["make", "--just-print", "-f", str(target), "ct",
                                         "CONTRACT_SCHEMA_RUNTIME_PLAN=" + plan],
                                        cwd=ROOT, text=True, capture_output=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual("scripts/contracts/check.py runtime" in result.stdout, bool(plan))
                self.assertIn("original-runtime", result.stdout)
            static = subprocess.run(["make", "--just-print", "-f", str(target), "check-contract",
                                     "CONTRACT_SCHEMA_BASE=HEAD"],
                                    cwd=ROOT, text=True, capture_output=True)
            self.assertIn('check.py diff --base "HEAD"', static.stdout)


if __name__ == "__main__":
    unittest.main()
