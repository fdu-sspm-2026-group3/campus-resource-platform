"""Real Compose rendering keeps receipt secrets independent from RSA replacement."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class ReceiptKeyOverlayTest(unittest.TestCase):
    def resolve(self, environment, supplied):
        with tempfile.TemporaryDirectory() as directory:
            env_file = Path(directory) / "fixture.env"
            env_file.write_text((ROOT / "infra/compose/.env.example").read_text())
            child = dict(os.environ, POSTGRES_DB_SUFFIX=environment,
                         IDENTITY_KEY_DIRECTORY=str(Path(directory) / "rsa"))
            child.pop("IDENTITY_RECEIPT_KEY_DIRECTORY", None)
            if supplied:
                child["IDENTITY_RECEIPT_KEY_DIRECTORY"] = str(Path(directory) / "receipts")
            result = subprocess.run([
                "docker", "compose", "--env-file", str(env_file), "-p", "csp-" + environment,
                "-f", str(ROOT / "infra/compose/docker-compose.base.yml"),
                "-f", str(ROOT / ("infra/compose/docker-compose." + environment + ".yml")),
                "-f", str(ROOT / "infra/compose/docker-compose.identity-key.yml"),
                "-f", str(ROOT / "infra/compose/docker-compose.identity-receipt-key.yml"),
                "config", "--format", "json"], cwd=ROOT, env=child, capture_output=True, text=True)
            return result.returncode, json.loads(result.stdout) if result.returncode == 0 else None, result.stderr

    def test_req_d_002_receipt_and_rsa_mounts_remain_separate_and_read_only(self):
        for environment in ("dev", "test", "prod"):
            with self.subTest(environment=environment):
                code, config, _ = self.resolve(environment, True)
                self.assertEqual(0, code)
                identity = config["services"]["d-identity"]
                env = identity["environment"]
                self.assertEqual("/home/csp/.csp/identity-receipts/mac.key", env["D_IDENTITY_RECEIPT_KEY_FILE"])
                self.assertEqual("false", env["D_IDENTITY_RECEIPT_KEY_CREATE_ENABLED"])
                targets = {v["target"]: v for v in identity["volumes"]}
                for target, suffix in (("/home/csp/.csp/identity", "/rsa"),
                                       ("/home/csp/.csp/identity-receipts", "/receipts")):
                    self.assertTrue(targets[target]["read_only"])
                    self.assertFalse(targets[target]["bind"]["create_host_path"])
                    self.assertTrue(targets[target]["source"].endswith(suffix))

    def test_req_d_002_receipt_mount_refuses_missing_explicit_directory(self):
        code, _, error = self.resolve("prod", False)
        self.assertNotEqual(0, code)
        self.assertIn("IDENTITY_RECEIPT_KEY_DIRECTORY", error)


if __name__ == "__main__":
    unittest.main()
