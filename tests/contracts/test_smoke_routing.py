"""REQ-X-013: run real Make/check/smoke scripts with a recording HTTP transport fixture."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import yaml
from test_diff import ROOT

SPACE = {
    "openapi": "3.1.0", "info": {"title": "space", "version": "v1"},
    "servers": [
        {"url": "http://localhost:18085/api/d/space/v1", "description": "dev"},
        {"url": "http://localhost:28085/api/d/space/v1", "description": "test"},
        {"url": "http://localhost:38085/api/d/space/v1", "description": "prod"}],
    "paths": {
        "/rooms": {"get": {"responses": {"200": {"description": "ok"}}}},
        "/v2/consumer/rooms": {"servers": [{"url": "/api/d/space"}],
                               "get": {"responses": {"200": {"description": "ok"}}}},
        "/v2/rooms": {"servers": [{"url": "/wrong"}],
                      "get": {"servers": [{"url": "/api/d/space"}],
                              "responses": {"200": {"description": "ok"}}}}}}


class SmokeRoutingTest(unittest.TestCase):
    def run_smoke(self, env="test", mode="check", explicit=None, space=None):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            for file in ("scripts/lib/common.sh", "scripts/check-contract.sh", "tests/e2e/contract-smoke.sh"):
                target = repo / file
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(ROOT / file, target)
            shutil.copytree(ROOT / "scripts/contracts", repo / "scripts/contracts")
            (repo / "tests/e2e/contract-smoke.sh").chmod(0o755)
            (repo / "contracts").mkdir()
            for service in ("m1-seat", "m2-room", "m3-ticket", "d-identity", "d-notify"):
                (repo / f"contracts/{service}.v1.yaml").write_text("openapi: 3.1.0\npaths: {}\n")
            (repo / "contracts/d-space.v1.yaml").write_text(yaml.safe_dump(SPACE if space is None else space))
            (repo / "tests/e2e/smoke-pending.txt").write_text("")
            (repo / "Makefile").write_text('ct:\n\t@bash scripts/check-contract.sh --runtime\n')
            curl = repo / "curl"
            curl.write_text("""#!/usr/bin/env bash
url="${@: -1}"
printf '%s\\n' "$url" >> "$SMOKE_URL_LOG"
case "$url" in
  */actuator/health) exit 0 ;;
  http://localhost:28085/api/d/space/v1/rooms) printf 200 ;;
  http://localhost:28085/api/d/space/v2/consumer/rooms) printf 200 ;;
  http://localhost:28085/api/d/space/v2/rooms) printf 200 ;;
  *) printf 404 ;;
esac
""")
            curl.chmod(0o755)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            command = ["make", "ct", "ENV=" + env] if mode == "check" else ["bash", "tests/e2e/contract-smoke.sh"]
            if explicit:
                command.append(explicit)
            result = subprocess.run(command, cwd=repo, capture_output=True, text=True, timeout=15,
                                    env={**os.environ, "ENV": env, "PYTHON": sys.executable,
                                         "PATH": f"{repo}{os.pathsep}{os.environ['PATH']}",
                                         "SMOKE_URL_LOG": str(repo / "urls")})
            urls = (repo / "urls").read_text().splitlines() if (repo / "urls").exists() else []
            return result, urls

    def test_req_x_013_make_ct_inherits_explicit_test_environment(self):
        result, urls = self.run_smoke()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(urls)
        self.assertTrue(all("localhost:28085/" in url for url in urls))
        self.assertNotIn("/v1/v2/", " ".join(urls))

    def test_req_x_013_path_and_operation_servers_override_root(self):
        result, urls = self.run_smoke(mode="direct", explicit="test")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("http://localhost:28085/api/d/space/v1/rooms", urls)
        self.assertIn("http://localhost:28085/api/d/space/v2/consumer/rooms", urls)
        self.assertIn("http://localhost:28085/api/d/space/v2/rooms", urls)

    def test_req_x_013_direct_smoke_inherits_env_and_unknown_env_fails(self):
        result, urls = self.run_smoke(mode="direct")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertTrue(all("localhost:28085/" in url for url in urls))
        invalid, urls = self.run_smoke(env="typo", mode="direct")
        self.assertNotEqual(invalid.returncode, 0, invalid.stdout)
        self.assertEqual(urls, [])


if __name__ == "__main__":
    unittest.main()
