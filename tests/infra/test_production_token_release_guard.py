"""REQ-P-032：生产发布前真实systemctl状态守卫，不替代原生审核。"""
import importlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
from release_manifest import ReleaseError


class ReleaseGuardTest(unittest.TestCase):
    def test_req_p_032_active_or_unknown_maintenance_blocks_publication(self):
        mod = importlib.import_module("codearts_runtime")
        with tempfile.TemporaryDirectory() as folder:
            binary = Path(folder) / "systemctl"
            binary.write_text("#!/bin/sh\nprintf '%s\\n' \"$UNIT_STATE\"\nexit \"$UNIT_EXIT\"\n")
            binary.chmod(0o700)
            for state, exit_code, accepted in (
                    ("active", "0", False), ("activating", "0", False),
                    ("inactive", "3", True), ("unknown", "4", True), ("failed", "1", False)):
                with self.subTest(state=state), patch.dict(os.environ, {
                        "PATH": folder + os.pathsep + os.environ["PATH"],
                        "UNIT_STATE": state, "UNIT_EXIT": exit_code}):
                    if accepted:
                        mod.maintenance_stopped()
                    else:
                        with self.assertRaises(ReleaseError):
                            mod.maintenance_stopped()


if __name__ == "__main__":
    unittest.main()
