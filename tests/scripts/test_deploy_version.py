import contextlib
import http.server
import importlib.util
import io
import json
import pathlib
import subprocess
import threading
import unittest


def load_check():
    path = pathlib.Path(__file__).resolve().parents[2] / "scripts/check-deploy-version.py"
    spec = importlib.util.spec_from_file_location("check_deploy_version", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class DeployVersionTest(unittest.TestCase):
    commit = "a" * 40

    def check(self, response, status=200):
        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path != "/actuator/info":
                    self.send_error(404)
                    return
                self.send_response(status)
                self.end_headers()
                self.wfile.write(response)

            def log_message(self, *_args):
                pass

        verifier = load_check()
        with http.server.HTTPServer(("127.0.0.1", 0), Handler) as server:
            runner = threading.Thread(target=server.handle_request)
            server.timeout = 3
            runner.start()
            try:
                with contextlib.redirect_stdout(io.StringIO()):
                    return verifier.verify({"m3-ticket": server.server_port}, self.commit)
            finally:
                runner.join()

    def info(self, commit, service="m3-ticket"):
        return json.dumps({
            "service": service,
            "git": {"commit": {"id": commit}},
            "build": {"version": "0.1.0-SNAPSHOT"},
        }, indent=2).encode()

    def test_req_p_015_accepts_full_matching_commit(self):
        self.assertEqual(self.check(self.info(self.commit)), 0)

    def test_req_p_015_rejects_old_short_and_unknown_commit(self):
        for commit in ("b" * 40, self.commit[:7], "unknown"):
            with self.subTest(commit=commit):
                self.assertNotEqual(self.check(self.info(commit)), 0)

    def test_req_p_015_rejects_generic_id_and_wrong_service(self):
        self.assertNotEqual(self.check(json.dumps({"id": self.commit}).encode()), 0)
        self.assertNotEqual(self.check(self.info(self.commit, "m2-room")), 0)

    def test_req_p_014_rejects_unavailable_or_invalid_info(self):
        self.assertNotEqual(self.check(b"unavailable", 503), 0)
        self.assertNotEqual(self.check(b"<html>not info</html>"), 0)

    def test_req_p_014_test_deploy_waits_for_health_and_checks_version(self):
        dry_run = subprocess.check_output(
            ["make", "--no-print-directory", "-n", "deploy-test"],
            cwd=pathlib.Path(__file__).resolve().parents[2],
            text=True,
        )
        compose = next(line for line in dry_run.splitlines() if " up -d --build" in line)
        self.assertIn("--wait --wait-timeout", compose)
        self.assertIn("check-deploy-version.py", dry_run)


if __name__ == "__main__":
    unittest.main()
