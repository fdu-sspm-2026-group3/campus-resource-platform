import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest


ROOT = pathlib.Path(__file__).resolve().parents[2]


class E2eEntrypointTest(unittest.TestCase):
    def run_e2e(self, chains):
        with tempfile.TemporaryDirectory() as directory:
            repo = pathlib.Path(directory)
            for file in ("scripts/lib/common.sh", "tests/e2e/run.sh"):
                target = repo / file
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(ROOT / file, target)
            commands = repo / "bin"
            commands.mkdir()
            make = commands / "make"
            make.write_text("#!/usr/bin/env bash\nprintf 'make:%s\\n' \"$*\" >> \"$E2E_TRACE\"\n")
            make.chmod(0o755)
            scripts = repo / "tests/e2e"
            (scripts / "contract-smoke.sh").write_text('echo smoke >> "$E2E_TRACE"\n')
            for chain, exit_code in chains.items():
                path = scripts / f"{chain}.sh"
                path.write_text(f'echo "{chain}" >> "$E2E_TRACE"\nexit {exit_code}\n')
                path.chmod(0o755)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            trace = repo / "trace"
            # Exercise the real runner without starting Compose or writing business data.
            result = subprocess.run(
                ["bash", "tests/e2e/run.sh"], cwd=repo, capture_output=True,
                text=True, timeout=10,
                env={**os.environ, "ENV": "test", "STRICT": "0", "E2E_TRACE": str(trace),
                     "PATH": f"{commands}{os.pathsep}{os.environ['PATH']}"},
            )
            return result, trace.read_text().splitlines() if trace.exists() else []

    def test_req_x_011_missing_chain_blocks_before_startup(self):
        for present in ("chain-m3-m1", "chain-m2-m1"):
            with self.subTest(present=present):
                result, steps = self.run_e2e({present: 0})
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertEqual(steps, [])

    def test_req_x_011_chain_failure_is_propagated(self):
        result, steps = self.run_e2e({"chain-m3-m1": 0, "chain-m2-m1": 2})
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(steps, ["make:--no-print-directory ENV=test up", "smoke",
                                 "chain-m3-m1", "chain-m2-m1"])

    def test_req_x_011_success_runs_both_chains(self):
        result, steps = self.run_e2e({"chain-m3-m1": 0, "chain-m2-m1": 0})
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(steps, ["make:--no-print-directory ENV=test up", "smoke",
                                 "chain-m3-m1", "chain-m2-m1"])


if __name__ == "__main__":
    unittest.main()
