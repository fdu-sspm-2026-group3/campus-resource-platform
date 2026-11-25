"""Explicit temporary Ubuntu container test with real accounts and filesystem ownership."""
import fcntl
import os
from pathlib import Path
import pwd
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class LinuxOperatorTest(unittest.TestCase):
    def make(self, target, **values):
        return subprocess.run(["make", "-f", "Makefile", "-f", "scripts/cloud-tools.mk", target,
                               "PYTHON=python3", *(name + "=" + str(value) for name, value in values.items())],
                              cwd=ROOT, capture_output=True, text=True, timeout=10)

    def test_req_p_014_real_user_prepare_is_idempotent_and_does_not_touch_state(self):
        self.assertEqual(0, os.getuid())
        for _ in range(2):
            result = self.make("cloud-operator-prepare", CLOUD_OPERATOR_USER="csp-runner")
            self.assertEqual(0, result.returncode, result.stderr)
        account = pwd.getpwnam("csp-runner")
        self.assertGreaterEqual(account.pw_uid, 1000)
        self.assertNotEqual(10001, account.pw_uid)
        home = Path(account.pw_dir)
        self.assertEqual("/home/csp-runner", str(home))
        self.assertEqual(account.pw_uid, home.stat().st_uid)
        self.assertEqual(0o700, home.stat().st_mode & 0o777)
        groups = subprocess.check_output(["id", "-nG", "csp-runner"], text=True).split()
        self.assertIn("docker", groups)
        calls = Path(os.environ["OPERATOR_LOGINCTL_LOG"]).read_text().splitlines()
        self.assertTrue(all(line == "enable-linger csp-runner" for line in calls))
        self.assertFalse(Path("/var/lib/csp").exists())
        for user in ("root", "csp", "bad/name"):
            result = self.make("cloud-operator-prepare", CLOUD_OPERATOR_USER=user)
            self.assertNotEqual(0, result.returncode)

    def test_req_p_014_transfer_preserves_lock_inode_and_private_children_and_rejects_busy(self):
        result = self.make("cloud-operator-prepare", CLOUD_OPERATOR_USER="csp-runner")
        self.assertEqual(0, result.returncode, result.stderr)
        account = pwd.getpwnam("csp-runner")
        with tempfile.TemporaryDirectory() as folder:
            state = Path(folder) / "state"
            state.mkdir(mode=0o700)
            lock = state / "deploy.lock"
            lock.write_text("")
            lock.chmod(0o600)
            secret = state / "test" / "rsa"
            secret.mkdir(mode=0o700, parents=True)
            secret_file = secret / "signing.jwk"
            secret_file.write_text("secret.fixture.must.stay.private")
            secret_file.chmod(0o600)
            os.chown(secret, 10001, 10001)
            os.chown(secret_file, 10001, 10001)
            inode = lock.stat().st_ino
            with lock.open() as stream:
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
                result = self.make("cloud-state-transfer", CLOUD_STATE_DIR=state,
                                   CLOUD_STATE_TRANSFER_USER="csp-runner")
                self.assertNotEqual(0, result.returncode)
                self.assertIn("CLOUD_DEPLOYMENT_BUSY", result.stderr)
                self.assertEqual(0, lock.stat().st_uid)
            result = self.make("cloud-state-transfer", CLOUD_STATE_DIR=state,
                               CLOUD_STATE_TRANSFER_USER="csp-runner")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(inode, lock.stat().st_ino)
            self.assertEqual(account.pw_uid, state.stat().st_uid)
            self.assertEqual(account.pw_uid, lock.stat().st_uid)
            self.assertEqual(10001, secret.stat().st_uid)
            self.assertEqual(10001, secret_file.stat().st_uid)
            self.assertEqual(0o700, secret.stat().st_mode & 0o777)
            self.assertEqual(0o600, secret_file.stat().st_mode & 0o777)
            self.assertEqual("secret.fixture.must.stay.private", secret_file.read_text())
            self.assertEqual(0, self.make("cloud-state-transfer", CLOUD_STATE_DIR=state,
                                         CLOUD_STATE_TRANSFER_USER="csp-runner").returncode)


if __name__ == "__main__":
    unittest.main()
