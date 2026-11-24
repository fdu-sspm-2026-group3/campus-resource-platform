"""Preserve literal values through actual Compose rendering, a private snapshot and container creation."""
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class SnapshotTest(unittest.TestCase):
    def test_req_p_032_snapshot_is_private_and_preserves_exact_environment_values(self):
        mod = importlib.import_module("production")
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder) / "model.json"
            source = Path(folder) / "source.json"
            value = "fixture$UNKNOWN_NAME$$literal" + chr(36) + "{OTHER_NAME}\nnext-line"
            source.write_text(json.dumps({"services": {"postgres": {"image": "postgres:16-alpine",
                "environment": {"PASSWORD": chr(36) + "{FIXTURE_PASSWORD}"}}}}))
            project = "csp-release-snapshot-" + uuid.uuid4().hex
            rendered = subprocess.run(["docker", "compose", "-p", project, "-f", str(source),
                                      "config", "--format", "json"], env=dict(os.environ, FIXTURE_PASSWORD=value),
                                      capture_output=True, text=True, timeout=15)
            self.assertEqual(0, rendered.returncode)
            mod.write_config(file, json.loads(rendered.stdout))
            self.assertEqual(0o600, file.stat().st_mode & 0o777)
            command = ["docker", "compose", "-p", project, "-f", str(file)]
            try:
                created = subprocess.run(command + ["create", "--pull", "missing", "--no-build", "--no-deps", "postgres"],
                                         capture_output=True, text=True, timeout=60)
                self.assertEqual(0, created.returncode)
                container = subprocess.check_output(command + ["ps", "-aq"], text=True).strip()
                data = json.loads(subprocess.check_output(["docker", "inspect", container], text=True))[0]
                actual = dict(line.split("=", 1) for line in data["Config"]["Env"])["PASSWORD"]
                self.assertTrue(value == actual)
                self.assertEqual("created", data["State"]["Status"])
            finally:
                self.assertTrue(project.startswith("csp-release-snapshot-") and project != "csp-prod")
                cleaned = subprocess.run(command + ["down", "--volumes"], capture_output=True, text=True, timeout=30)
                self.assertEqual(0, cleaned.returncode)


if __name__ == "__main__":
    unittest.main()
