"""REQ-P-014：真实HTTP续期等待共享锁，解锁后复用令牌应用。"""
import importlib.util
import json
import os
from pathlib import Path
import selectors
import subprocess
import sys
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "infra/tests"))
sys.path.insert(0, str(ROOT / "tests/infra"))
import test_cloud_safe_apply as cloud
import test_identity_credentials as identity


def module():
    spec = importlib.util.spec_from_file_location("watch_apply", ROOT / "scripts/cloud-identity-watch.py")
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


class WatchApplyTest(unittest.TestCase):
    def test_req_p_014_cloud_mode_requires_test_commit_private_state_and_no_source_compose(self):
        fixture = cloud.CloudSafeApplyTest()
        fixture.setUp()
        try:
            directory = fixture.tokens.parent
            credentials = directory / "credentials.json"
            credentials.write_text(json.dumps({"environment": "test", "service": "m1-seat"}))
            credentials.chmod(0o600)
            config = directory / "watch.json"
            data = {"environment": "test", "service": "m1-seat", "credentials_file": str(credentials),
                    "token_file": str(directory / "token.json"), "token_env_file": str(fixture.tokens),
                    "apply": True, "apply_mode": "cloud-test", "apply_commit": cloud.COMMIT,
                    "state_dir": str(fixture.state), "env_file": str(fixture.env_file)}
            config.write_text(json.dumps(data))
            config.chmod(0o600)
            self.assertEqual("cloud-test", module().configuration(config)[1]["apply_mode"])
            for change in ({"apply_commit": "short"}, {"environment": "prod"},
                           {"state_dir": str(ROOT)}, {"apply_mode": "unknown"}):
                config.write_text(json.dumps(data | change))
                with self.subTest(field=next(iter(change))), self.assertRaises(Exception):
                    module().configuration(config)
        finally:
            fixture.tearDown()

    def test_req_p_014_real_http_watch_persists_pending_and_applies_after_lock_release(self):
        fixture = cloud.CloudSafeApplyTest()
        fixture.setUp()
        source = identity.IdentityCredentialsTest()
        source.setUp()
        process = None
        try:
            source.issue()
            directory = fixture.tokens.parent
            credentials = directory / "credentials.json"
            data = json.loads(source.credentials.read_text())
            data["environment"] = "test"
            credentials.write_text(json.dumps(data))
            credentials.chmod(0o600)
            config = directory / "watch.json"
            config.write_text(json.dumps({
                "environment": "test", "service": "m1-seat", "credentials_file": str(credentials),
                "token_file": str(directory / "token.json"), "token_env_file": str(fixture.tokens),
                "base_url": source.environment["IDENTITY_BASE_URL"], "apply": True,
                "apply_mode": "cloud-test", "apply_commit": cloud.COMMIT, "state_dir": str(fixture.state),
                "env_file": str(fixture.env_file), "cycles": 1}))
            config.chmod(0o600)
            # watch丢弃继承的秘密；测试传输路径写入私有可执行夹具。
            binary = Path(fixture.child["PATH"].split(os.pathsep)[0]) / "docker"
            code = binary.read_text()
            for name, path in (("DOCKER_FIXTURE", fixture.fixture), ("DOCKER_CAPTURE", fixture.capture),
                               ("DOCKER_MODEL", fixture.model)):
                code = code.replace("os.environ['" + name + "']", repr(str(path)))
            binary.write_text(code)
            from cloud_lock import deployment_lock
            pending = b""
            with deployment_lock(fixture.state / "deploy.lock"):
                process = subprocess.Popen([sys.executable, "-B", str(ROOT / "scripts/cloud-identity-watch.py"),
                                            "run", "--config", str(config)], env=fixture.child,
                                           stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                # 文件落盘早于取锁，必须看到真实锁忙结果后才允许解锁。
                deadline = time.monotonic() + 10
                with selectors.DefaultSelector() as selector:
                    selector.register(process.stdout, selectors.EVENT_READ)
                    while b"reason=CLOUD_DEPLOYMENT_BUSY" not in pending and time.monotonic() < deadline:
                        if selector.select(timeout=min(.1, max(0, deadline - time.monotonic()))):
                            chunk = os.read(process.stdout.fileno(), 4096)
                            if not chunk:
                                break
                            pending += chunk
                self.assertIn(b"reason=CLOUD_DEPLOYMENT_BUSY", pending)
                self.assertTrue((directory / "token.json").is_file(), "watch must renew before awaiting application")
                self.assertIsNone(process.poll())
                self.assertFalse(fixture.model.exists())
            stdout, stderr = process.communicate(timeout=12)
            stdout = pending + stdout
            self.assertEqual(0, process.returncode, stderr.decode())
            issued = json.loads((directory / "token.json").read_text())["accessToken"]
            self.assertEqual(1, len(source.state["service_tokens"]), "lock retry must reuse renewed token")
            self.assertEqual(issued, json.loads(fixture.model.read_text())["services"]["m1-seat"]
                             ["environment"]["D_NOTIFY_M1_TOKEN"])
            self.assertIn(b"status=pending", stdout)
            self.assertIn(b"status=updated", stdout)
            self.assertNotIn(issued.encode(), stdout + stderr)
        finally:
            if process and process.poll() is None:
                process.terminate()
                process.communicate(timeout=2)
            source.tearDown()
            fixture.tearDown()


if __name__ == "__main__":
    unittest.main()
