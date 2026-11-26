"""REQ-X-013: real curl and sockets expose version omissions and authentication classification."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
import yaml
from test_diff import ROOT


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.server.received.append((self.path, self.headers.get("Authorization")))
        status = 200 if self.path == "/actuator/health" or "/v1/" in self.path else self.server.v2status
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b"{}")

    def log_message(self, *_):
        pass


class SmokeVersionsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.repo = Path(self.temp.name)
        for name in ("scripts/lib/common.sh", "scripts/check-contract.sh", "tests/e2e/contract-smoke.sh"):
            target = self.repo / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / name, target)
        shutil.copytree(ROOT / "scripts/contracts", self.repo / "scripts/contracts")
        (self.repo / "contracts").mkdir()
        for service in ("m1-seat", "m3-ticket", "d-identity", "d-space", "d-notify"):
            (self.repo / f"contracts/{service}.v1.yaml").write_text("paths: {}\n")
        for version in ("v1", "v2"):
            spec = {"openapi": "3.1.0", "info": {"title": "m2", "version": version},
                    "servers": [{"url": "/api/m2/" + version}],
                    "paths": {"/room-bookings": {"get": {"responses": {"200": {"description": "ok"}}}}}}
            (self.repo / f"contracts/m2-room.{version}.yaml").write_text(yaml.safe_dump(spec))
        (self.repo / "tests/e2e/smoke-pending.txt").write_text("")
        (self.repo / "Makefile").write_text("ct:\n\t@bash scripts/check-contract.sh --runtime\n")
        (self.repo / "tests/e2e/contract-smoke.sh").chmod(0o755)
        self.http = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.http.v2status, self.http.received = 200, []
        self.thread = threading.Thread(target=self.http.serve_forever, daemon=True)
        self.thread.start()
        wrapper = self.repo / "curl"
        wrapper.write_text("""#!/usr/bin/env bash
args=("$@")
last=$((${#args[@]}-1))
args[$last]="${args[$last]/localhost:28082/127.0.0.1:$SMOKE_SOCKET_PORT}"
exec "$SMOKE_REAL_CURL" "${args[@]}"
""")
        wrapper.chmod(0o755)
        self.env = {**os.environ, "PATH": str(self.repo) + os.pathsep + os.environ["PATH"],
                    "ENV": "test", "PYTHON": sys.executable, "STRICT": "0",
                    "SMOKE_REAL_CURL": shutil.which("curl"), "SMOKE_SOCKET_PORT": str(self.http.server_port)}
        for key in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "CONTRACT_SCHEMA_RUNTIME_PLAN"):
            self.env.pop(key, None)
        subprocess.run(["git", "init", "-q"], cwd=self.repo, check=True)

    def tearDown(self):
        self.http.shutdown()
        self.http.server_close()
        self.thread.join()
        self.temp.cleanup()

    def smoke(self):
        return subprocess.run(["make", "--no-print-directory", "ct", "ENV=test"],
                              cwd=self.repo, env=self.env, capture_output=True, text=True, timeout=15)

    def test_req_x_013_actual_smoke_probes_v1_and_v2_same_path_and_health_once(self):
        result = self.smoke()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual([path for path, _ in self.http.received],
                         ["/actuator/health", "/api/m2/v1/room-bookings", "/api/m2/v2/room-bookings"])
        self.assertIn("2 个契约操作", result.stdout)
        self.assertTrue(all(token is None for _, token in self.http.received))

    def test_req_x_013_v2_auth_rejection_is_unverified_and_strict_fails(self):
        self.http.v2status = 401
        result = self.smoke()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("1 个接口因鉴权拒绝未验证", result.stdout)
        self.assertIn("m2-room.v2", result.stdout)
        self.env["STRICT"] = "1"
        result = self.smoke()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("1 个接口因鉴权拒绝未验证", result.stdout)

    def test_req_x_013_v1_pending_entry_does_not_mask_v2_missing_route(self):
        self.http.v2status = 404
        (self.repo / "tests/e2e/smoke-pending.txt").write_text("m2-room GET /room-bookings # GAP-024\n")
        result = self.smoke()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("m2-room.v2 GET /room-bookings → 404", result.stdout)

    def test_req_x_013_v2_requires_actual_servers_instead_of_v1_fallback(self):
        path = self.repo / "contracts/m2-room.v2.yaml"
        spec = yaml.safe_load(path.read_text())
        spec.pop("servers")
        path.write_text(yaml.safe_dump(spec))
        result = self.smoke()
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("/api/m2/v2/room-bookings", [path for path, _ in self.http.received])
        self.assertIn("m2-room.v2", result.stdout)


if __name__ == "__main__":
    unittest.main()
