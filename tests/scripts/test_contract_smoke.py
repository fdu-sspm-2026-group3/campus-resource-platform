import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest
import sys


ROOT = pathlib.Path(__file__).resolve().parents[2]
CONTRACT = """paths:
  /rooms:
    get:
      responses:
        '200':
  /rooms/{id}:
    get:
      responses:
        '404':
"""


class ContractSmokeTest(unittest.TestCase):
    def run_smoke(self, strict, collection_status, detail_status, pending=""):
        with tempfile.TemporaryDirectory() as directory:
            repo = pathlib.Path(directory)
            for file in ("scripts/lib/common.sh", "tests/e2e/contract-smoke.sh"):
                target = repo / file
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(ROOT / file, target)
            shutil.copytree(ROOT / "scripts/contracts", repo / "scripts/contracts")
            (repo / "contracts").mkdir()
            for service in ("m1-seat", "m2-room", "m3-ticket", "d-identity", "d-notify"):
                (repo / f"contracts/{service}.v1.yaml").write_text("paths: {}\n")
            (repo / "contracts/d-space.v1.yaml").write_text(CONTRACT)
            (repo / "tests/e2e/smoke-pending.txt").write_text(pending)
            curl = repo / "curl"
            curl.write_text("""#!/usr/bin/env bash
case "${@: -1}" in
  */actuator/health) exit 0 ;;
  */rooms) printf '%s' "$SMOKE_COLLECTION_STATUS" ;;
  */rooms/*) printf '%s' "$SMOKE_DETAIL_STATUS" ;;
  *) exit 1 ;;
esac
""")
            curl.chmod(0o755)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            # The real script classifies outcomes; only the HTTP transport is a fixture.
            return subprocess.run(
                ["bash", "tests/e2e/contract-smoke.sh"], cwd=repo,
                capture_output=True, text=True, timeout=10,
                env={**os.environ, "ENV": "dev", "PYTHON": sys.executable,
                     "PATH": f"{repo}{os.pathsep}{os.environ['PATH']}",
                     "STRICT": str(strict), "SMOKE_COLLECTION_STATUS": str(collection_status),
                     "SMOKE_DETAIL_STATUS": str(detail_status)},
            )

    def test_req_x_013_auth_rejection_does_not_count_as_verified(self):
        result = self.run_smoke(0, 401, 403)
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn("2 个接口因鉴权拒绝未验证", result.stdout)
        self.assertNotIn("与实现一致", result.stdout)

    def test_req_x_013_pending_auth_rejection_does_not_suggest_removal(self):
        result = self.run_smoke(0, 403, 200, "d-space  GET /rooms  # GAP-024\n")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn("1 个接口按开发阶段待实现", result.stdout)
        self.assertNotIn("请从", result.stdout)

    def test_req_x_013_strict_mode_fails_when_access_is_not_verified(self):
        healthy = self.run_smoke(1, 200, 404)
        self.assertEqual(healthy.returncode, 0, healthy.stdout)
        result = self.run_smoke(1, 200, 403)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn("1 个接口因鉴权拒绝未验证", result.stdout)


if __name__ == "__main__":
    unittest.main()
