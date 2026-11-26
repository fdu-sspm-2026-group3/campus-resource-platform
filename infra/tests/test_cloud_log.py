"""REQ-P-014: real subprocess output is persisted privately while the build still runs."""
from contextlib import redirect_stdout
import importlib
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class CloudLogTest(unittest.TestCase):
    def test_req_p_014_live_output_is_private_and_never_echoes_build_secrets(self):
        module = importlib.import_module("cloud_log")
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            log = directory / "build.log"
            log.write_text("earlier-evidence\n")
            log.chmod(0o600)
            gate = directory / "finish"
            secret = "private.build.fixture.proof"
            command = [sys.executable, "-u", "-c",
                       "import sys,time; from pathlib import Path; "
                       "print(sys.argv[1],flush=True); "
                       "exec('while not Path(sys.argv[2]).exists(): time.sleep(.02)'); "
                       "print('stderr-evidence',file=sys.stderr,flush=True)", secret, str(gate)]
            outer = ("import sys,os; sys.path.insert(0,sys.argv[1]); from cloud_log import run_build; "
                     "run_build(sys.argv[3:],dict(os.environ),log_file=sys.argv[2],timeout=8)")
            process = subprocess.Popen([sys.executable, "-B", "-c", outer, str(ROOT / "scripts"),
                                        str(log), *command], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            try:
                deadline = time.monotonic() + 5
                while secret not in log.read_text() and time.monotonic() < deadline:
                    time.sleep(.02)
                self.assertIn(secret, log.read_text())
                self.assertIsNone(process.poll(), "log must be readable before command finishes")
                gate.touch()
                stdout, stderr = process.communicate(timeout=5)
                self.assertEqual(0, process.returncode, stderr.decode())
                self.assertNotIn(secret.encode(), stdout + stderr)
                self.assertIn(b"phase=compose status=running", stdout)
                self.assertIn(b"phase=compose status=completed", stdout)
                self.assertEqual("earlier-evidence\n" + secret + "\nstderr-evidence\n", log.read_text())
                self.assertEqual(0o600, log.stat().st_mode & 0o777)
            finally:
                if process.poll() is None:
                    process.terminate()
                    process.communicate(timeout=2)

    def test_req_p_014_unsafe_log_locations_are_rejected_before_subprocess(self):
        module = importlib.import_module("cloud_log")
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            log = directory / "build.log"
            marker = directory / "started"
            command = [sys.executable, "-c", "from pathlib import Path; import sys; Path(sys.argv[1]).touch()",
                       str(marker)]
            log.write_text("keep")
            log.chmod(0o644)
            unsafe = [log, ROOT / "build-private.log", Path("/build-private.log")]
            link = directory / "linked.log"
            link.symlink_to(log)
            unsafe.append(link)
            hardlink = directory / "hardlinked.log"
            os.link(log, hardlink)
            unsafe.append(hardlink)
            for path in unsafe:
                with self.subTest(kind=path.name), self.assertRaises(module.Failure):
                    module.run_build(command, dict(os.environ), log_file=path)
                self.assertFalse(marker.exists())
            hardlink.unlink()
            log.chmod(0o600)
            with patch.object(module.os, "getuid", return_value=os.getuid() + 1):
                with self.assertRaises(module.Failure):
                    module.run_build(command, dict(os.environ), log_file=log)
            directory.chmod(0o755)
            with self.assertRaises(module.Failure):
                module.run_build(command, dict(os.environ), log_file=log)
            self.assertEqual("keep", log.read_text())
            self.assertFalse(marker.exists())

    def test_req_p_014_failure_and_timeout_preserve_log_without_secret_console_output(self):
        module = importlib.import_module("cloud_log")
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "build.log"
            for code, expected, timeout in (
                    ("import sys; print('failure.fixture.secret',flush=True); sys.exit(7)", "CLOUD_BUILD_FAILED", 5),
                    ("import time; print('timeout.fixture.secret',flush=True); time.sleep(5)", "CLOUD_BUILD_TIMEOUT", .2)):
                console = io.StringIO()
                with redirect_stdout(console), self.assertRaisesRegex(module.Failure, expected):
                    module.run_build([sys.executable, "-u", "-c", code], dict(os.environ),
                                     log_file=log, timeout=timeout)
                self.assertNotIn("fixture.secret", console.getvalue())
                self.assertIn("phase=compose status=", console.getvalue())
            self.assertIn("failure.fixture.secret", log.read_text())
            self.assertIn("timeout.fixture.secret", log.read_text())
            self.assertEqual(0o600, log.stat().st_mode & 0o777)


if __name__ == "__main__":
    unittest.main()
