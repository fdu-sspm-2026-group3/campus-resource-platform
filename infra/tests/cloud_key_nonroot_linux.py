"""Explicit Linux fixture: actual nonroot cannot open keys, but can probe and write build state."""
import importlib
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from test_cloud_key_probe import KeyProbeTest


class LinuxKeyProbeTest(unittest.TestCase):
    def test_req_p_014_real_nonroot_secret_denial_and_private_state_writes(self):
        base = Path(os.environ["CLOUD_NONROOT_KEY_FIXTURE"])
        self.assertNotEqual(0, os.getuid())
        self.assertNotEqual(10001, os.getuid())
        for directory, filename in ((base / "test/rsa", "signing.jwk"), (base / "test/receipts", "mac.key")):
            self.assertEqual(10001, directory.stat().st_uid)
            self.assertEqual(0o700, directory.stat().st_mode & 0o777)
            with self.assertRaises(PermissionError):
                (directory / filename).read_bytes()
        fixture = KeyProbeTest()
        fixture.setUp()
        try:
            config = importlib.import_module("cloud_config")
            with patch.dict(os.environ, fixture.child | {
                    "IDENTITY_KEY_DIRECTORY": str(base / "test/rsa"),
                    "IDENTITY_RECEIPT_KEY_DIRECTORY": str(base / "test/receipts")}):
                self.assertEqual([base / "test/rsa", base / "test/receipts"], config.key_directories("test"))
            from cloud_lock import deployment_lock
            state = base / "state"
            with deployment_lock(state / "deploy.lock"), tempfile.TemporaryDirectory(dir=state) as folder:
                path = Path(folder) / "compose.json"
                descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                os.close(descriptor)
                self.assertEqual(os.getuid(), path.stat().st_uid)
                self.assertEqual(0o600, path.stat().st_mode & 0o777)
        finally:
            fixture.tearDown()


if __name__ == "__main__":
    unittest.main()
