"""REQ-P-014: restricted user unit preparation and real HTTP credential watch."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "tests/infra"))
import test_identity_credentials as fixtures


def module():
    path = ROOT / "scripts/cloud-identity-watch.py"
    if not path.is_file():
        raise AssertionError("watch systemd implementation missing")
    spec = importlib.util.spec_from_file_location("cloud_identity_watch", path)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


class IdentityWatchTest(unittest.TestCase):
    def fixture_config(self, folder, environment="test", service="m1-seat"):
        directory = folder / environment
        directory.mkdir(mode=0o700)
        credentials = directory / "credentials.json"
        credentials.write_text(json.dumps({"environment": environment, "service": service}))
        credentials.chmod(0o600)
        path = directory / "watch.json"
        path.write_text(json.dumps({"environment": environment, "service": service,
                                    "credentials_file": str(credentials),
                                    "token_file": str(directory / "token.json"),
                                    "token_env_file": str(directory / "tokens.env"), "apply": False}))
        path.chmod(0o600)
        return path

    def test_req_p_014_user_units_are_environment_specific_and_contain_only_paths(self):
        mod = module()
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            output = directory / "units"
            output.mkdir(mode=0o700)
            names = set()
            for environment in ("dev", "test", "prod"):
                path = self.fixture_config(directory, environment)
                unit = mod.prepare(path, output, sys.executable)
                names.add(unit.name)
                text = unit.read_text()
                self.assertIn("--config " + str(path), text)
                self.assertIn("WantedBy=default.target", text)
                self.assertIn("NoNewPrivileges=true", text)
                self.assertNotIn("User=root", text)
                self.assertNotIn("accessToken", text)
                self.assertNotIn("Environment=", text)
                self.assertEqual(0o600, unit.stat().st_mode & 0o777)
            self.assertEqual(3, len(names))

    def test_req_p_014_watch_rejects_token_values_cross_environment_and_prod_autoapply(self):
        mod = module()
        with tempfile.TemporaryDirectory() as folder:
            path = self.fixture_config(Path(folder), "prod")
            original = json.loads(path.read_text())
            for change in ({"accessToken": "secret.fixture.proof"}, {"apply": True},
                           {"environment": "dev"}):
                path.write_text(json.dumps(original | change))
                with self.subTest(change=change), self.assertRaises(Exception):
                    mod.configuration(path)
            path.write_text(json.dumps(original))
            path.chmod(0o644)
            with self.assertRaises(Exception):
                mod.configuration(path)

    def test_req_p_014_watch_cannot_overwrite_its_config_or_accept_non_path_values(self):
        mod = module()
        with tempfile.TemporaryDirectory() as folder:
            path = self.fixture_config(Path(folder))
            original = json.loads(path.read_text())
            for change in ({"token_file": str(path)}, {"token_env_file": str(path)},
                           {"credentials_file": 42}, {"base_url": 42}):
                path.write_text(json.dumps(original | change))
                before = path.read_bytes()
                with self.subTest(field=next(iter(change))):
                    with self.assertRaises(mod.Failure):
                        mod.configuration(path)
                    self.assertEqual(before, path.read_bytes())

    def test_req_p_014_install_rejects_root_and_wrong_unit_name_before_systemctl(self):
        mod = module()
        with tempfile.TemporaryDirectory() as folder:
            path = self.fixture_config(Path(folder))
            directory = Path(folder) / "units"
            directory.mkdir(mode=0o700)
            unit = mod.prepare(path, directory, sys.executable)
            with patch.object(mod.sys, "platform", "linux"), patch.object(mod.os, "getuid", return_value=0):
                with self.assertRaisesRegex(mod.Failure, "LINUX_NON_ROOT"):
                    mod.install(path)
            renamed = unit.with_name("unrelated.service")
            unit.rename(renamed)
            with patch.object(mod.sys, "platform", "linux"), patch.dict(
                    os.environ, IDENTITY_WATCH_UNIT_FILE=str(renamed), IDENTITY_WATCH_PYTHON=sys.executable), \
                    patch.object(mod.Path, "home", return_value=Path(folder) / "home"):
                with self.assertRaisesRegex(mod.Failure, "WATCH_UNIT_NAME_MISMATCH"):
                    mod.install(path)

    def test_req_p_014_watch_uses_real_http_and_publishes_all_m1_slots(self):
        module()
        fixture = fixtures.IdentityCredentialsTest()
        fixture.setUp()
        try:
            fixture.issue()
            config = fixture.folder / "watch.json"
            config.write_text(json.dumps({
                "environment": "dev", "service": "m1-seat",
                "credentials_file": str(fixture.credentials), "token_file": str(fixture.tokens),
                "token_env_file": str(fixture.env_file), "base_url": fixture.environment["IDENTITY_BASE_URL"],
                "apply": False, "cycles": 1}))
            config.chmod(0o600)
            # Existing fixture directory lacks an environment segment; move its private state.
            directory = fixture.folder / "dev"
            directory.mkdir(mode=0o700)
            for path in (fixture.credentials, config):
                path.rename(directory / path.name)
            config = directory / "watch.json"
            value = json.loads(config.read_text())
            value.update(credentials_file=str(directory / fixture.credentials.name),
                         token_file=str(directory / "token.json"), token_env_file=str(directory / "tokens.env"))
            config.write_text(json.dumps(value))
            result = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/cloud-identity-watch.py"),
                                     "run", "--config", str(config)], cwd=ROOT,
                                    capture_output=True, text=True, timeout=10)
            self.assertEqual(0, result.returncode, result.stderr)
            values = dict(line.split("=", 1) for line in (directory / "tokens.env").read_text().splitlines())
            issued = json.loads((directory / "token.json").read_text())["accessToken"]
            self.assertEqual({"D_IDENTITY_AUDIT_TOKEN", "M1_CHECKIN_CONFIG_TOKEN", "D_NOTIFY_M1_TOKEN"}, set(values))
            self.assertEqual({issued}, set(values.values()))
            self.assertNotIn(issued, result.stdout + result.stderr)
        finally:
            fixture.tearDown()


if __name__ == "__main__":
    unittest.main()
