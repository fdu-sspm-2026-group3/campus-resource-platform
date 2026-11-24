"""The private snapshot must preserve literal dollars, not interpolate secrets a second time."""
import importlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class SnapshotTest(unittest.TestCase):
    def test_req_p_032_snapshot_is_private_and_preserves_exact_environment_values(self):
        mod = importlib.import_module("production")
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder) / "model.json"
            value = "fixture$UNKNOWN_NAME$$literal" + chr(36) + "{OTHER_NAME}\nnext-line"
            model = {"services": {"postgres": {"image": "postgres:16-alpine", "environment": {"PASSWORD": value}}}}
            mod.write_config(file, model)
            self.assertEqual(0o600, file.stat().st_mode & 0o777)
            result = subprocess.run(["docker", "compose", "-p", "csp-prod", "-f", str(file),
                                     "config", "--format", "json"], capture_output=True, text=True, timeout=15)
            self.assertEqual(0, result.returncode)
            actual = json.loads(result.stdout)["services"]["postgres"]["environment"]["PASSWORD"]
            self.assertTrue(value == actual)


if __name__ == "__main__":
    unittest.main()
