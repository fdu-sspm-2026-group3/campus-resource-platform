"""Read-only proof that the key overlay selects an existing private directory."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class IdentityKeyOverlayTest(unittest.TestCase):
    def resolve(self, environment, supplied):
        with tempfile.TemporaryDirectory() as directory:
            env_file = Path(directory) / "fixture.env"
            env_file.write_text((ROOT / "infra/compose/.env.example").read_text())
            child = dict(os.environ, POSTGRES_DB_SUFFIX=environment)
            child.pop("IDENTITY_KEY_DIRECTORY", None)
            if supplied:
                child["IDENTITY_KEY_DIRECTORY"] = str(Path(directory) / "private-keys")
            command = ["docker", "compose", "--env-file", str(env_file), "-p", "csp-" + environment,
                       "-f", str(ROOT / "infra/compose/docker-compose.base.yml"),
                       "-f", str(ROOT / ("infra/compose/docker-compose." + environment + ".yml")),
                       "-f", str(ROOT / "infra/compose/docker-compose.identity-key.yml"),
                       "config", "--format", "json"]
            result = subprocess.run(command, cwd=ROOT, env=child, capture_output=True, text=True)
            if result.returncode:
                return result.returncode, None, result.stderr
            return 0, json.loads(result.stdout), ""

    def test_req_d_002_key_overlay_is_read_only_and_never_auto_creates_a_host_directory(self):
        for environment in ("dev", "test", "prod"):
            with self.subTest(environment=environment):
                code, config, _ = self.resolve(environment, True)
                self.assertEqual(0, code)
                identity = config["services"]["d-identity"]
                self.assertEqual("/home/csp/.csp/identity/signing.jwk",
                                 identity["environment"]["D_IDENTITY_JWT_KEY_FILE"])
                self.assertEqual("false", identity["environment"]["D_IDENTITY_JWT_KEY_CREATE_ENABLED"])
                mounts = [v for v in identity["volumes"] if v["target"] == "/home/csp/.csp/identity"]
                self.assertEqual(1, len(mounts))
                self.assertTrue(mounts[0]["read_only"])
                self.assertFalse(mounts[0]["bind"]["create_host_path"])
                self.assertTrue(mounts[0]["source"].endswith("/private-keys"))

    def test_req_d_002_key_overlay_requires_an_explicit_directory(self):
        code, _, error = self.resolve("dev", False)
        self.assertNotEqual(0, code)
        self.assertIn("IDENTITY_KEY_DIRECTORY", error)


if __name__ == "__main__":
    unittest.main()
