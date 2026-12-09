"""验证真实发布子进程的错误诊断和有限推送恢复。"""
from contextlib import redirect_stderr, redirect_stdout
import importlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
import test_production_publisher as fixtures

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class PublishDiagnosticsTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("publish_release")

    def test_req_p_032_real_failed_build_keeps_error_but_redacts_credentials_and_controls(self):
        child = dict(os.environ, GITHUB_TOKEN="fixture-github-secret", SMTP_PASSWORD="fixture-mail-secret")
        command = [sys.executable, "-c",
                   "import sys; print('TLS handshake timeout fixture-github-secret', file=sys.stderr); "
                   "print('password=fixture-mail-secret Authorization: Bearer fixture-bearer', file=sys.stderr); "
                   "print('\\x1b[31mregistry unavailable\\x1b[0m', file=sys.stderr); sys.exit(7)"]
        stderr = io.StringIO()
        with redirect_stderr(stderr), self.assertRaises(self.mod.ReleaseError):
            self.mod.run(command, child)
        logged = stderr.getvalue()
        self.assertIn("TLS handshake timeout", logged)
        self.assertIn("registry unavailable", logged)
        self.assertNotIn("fixture-github-secret", logged)
        self.assertNotIn("fixture-mail-secret", logged)
        self.assertNotIn("fixture-bearer", logged)
        self.assertNotIn("\x1b", logged)

    def test_req_p_032_success_output_is_returned_without_printing_inspect_or_login_secrets(self):
        command = [sys.executable, "-c", "print('fixture-private-result')"]
        stderr = io.StringIO()
        with redirect_stderr(stderr):
            self.assertEqual("fixture-private-result\n", self.mod.run(command))
        self.assertEqual("", stderr.getvalue())

    def test_req_p_032_registry_push_recovers_transient_failure_and_stops_at_three_attempts(self):
        with tempfile.TemporaryDirectory() as folder:
            state = Path(folder) / "attempts"
            script = Path(folder) / "docker"
            script.write_text(
                "#!" + sys.executable + "\n"
                "from pathlib import Path\nimport sys\n"
                "state=Path(" + repr(str(state)) + ")\n"
                "count=int(state.read_text())+1 if state.exists() else 1\n"
                "state.write_text(str(count))\n"
                "print('received unexpected HTTP status: 503 Service Unavailable', file=sys.stderr)\n"
                "sys.exit(0 if count == 3 else 1)\n")
            script.chmod(0o700)
            child = dict(os.environ, PATH=folder + os.pathsep + os.environ["PATH"])
            clock = SimpleNamespace(monotonic=time.monotonic, sleep=Mock())
            with patch.object(self.mod, "time", clock), redirect_stderr(io.StringIO()):
                self.mod.run(["docker", "push", "ghcr.io/fixture/service:v1.0.0"], child)
            self.assertEqual("3", state.read_text())
            self.assertEqual(2, clock.sleep.call_count)
            state.unlink()
            script.write_text(script.read_text().replace("0 if count == 3 else 1", "1"))
            clock = SimpleNamespace(monotonic=time.monotonic, sleep=Mock())
            with patch.object(self.mod, "time", clock), redirect_stderr(io.StringIO()):
                with self.assertRaises(self.mod.ReleaseError):
                    self.mod.run(["docker", "push", "ghcr.io/fixture/service:v1.0.0"], child)
            self.assertEqual("3", state.read_text())
            self.assertEqual(2, clock.sleep.call_count)

    def test_req_p_032_auth_denial_and_build_failure_never_retry(self):
        for command, error in ((["docker", "push", "fixture"], "denied: permission denied"),
                               (["docker", "build", "fixture"], "503 Service Unavailable")):
            clock = SimpleNamespace(monotonic=time.monotonic, sleep=Mock())
            with self.subTest(command=command), patch.object(self.mod, "time", clock):
                with patch.object(self.mod.subprocess, "run",
                                  return_value=subprocess.CompletedProcess(command, 1, "", error)) as runner:
                    with redirect_stderr(io.StringIO()), self.assertRaises(self.mod.ReleaseError):
                        self.mod.run(command)
                self.assertEqual(1, runner.call_count)
                clock.sleep.assert_not_called()

    def test_req_p_032_each_image_records_build_push_inspect_phases(self):
        fixture = fixtures.PublisherTest(methodName="runTest")
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        output = io.StringIO()
        with redirect_stdout(output):
            fixture.publish()
        for service in self.mod.SERVICES:
            for phase in ("build", "push", "inspect"):
                self.assertIn("RELEASE_STEP service=" + service + " phase=" + phase, output.getvalue())
        self.assertEqual(7, len([call for call in fixture.calls if call[1] == "push"]))


if __name__ == "__main__":
    unittest.main()
