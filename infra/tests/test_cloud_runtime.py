"""REQ-P-014: actual file and process boundaries, no cloud mutation."""
import importlib.util
import multiprocessing
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


def load():
    script = ROOT / "scripts/cloud-runtime.py"
    if not script.is_file():
        raise AssertionError("cloud runtime implementation missing")
    spec = importlib.util.spec_from_file_location("cloud_runtime", script)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def competing_lock(path, queue):
    try:
        with load().deployment_lock(Path(path)):
            queue.put("acquired")
    except Exception as failure:
        queue.put(str(failure))


class CloudRuntimeTest(unittest.TestCase):
    def test_req_p_014_test_source_reports_actual_checkout_branch(self):
        module = load()
        metadata = module.source_metadata(dict(os.environ))
        expected = subprocess.check_output(["git", "rev-parse", "--abbrev-ref", "HEAD"],
                                           cwd=ROOT, text=True).strip()
        self.assertEqual(expected, metadata["GIT_COMMIT_BRANCH"])
        self.assertEqual(subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT,
                                                text=True).strip(), metadata["GIT_COMMIT_ID"])

    def test_req_p_014_empty_web_binding_defaults_to_loopback(self):
        import cloud_config
        self.assertEqual(".".join(("127", "0", "0", "1")), cloud_config.web_binding(""))
        self.assertEqual("0.0.0.0", cloud_config.web_binding("0.0.0.0"))
        for value in ("127.0.1", "localhost", "example.com"):
            with self.subTest(value=value), self.assertRaises(Exception):
                cloud_config.web_binding(value)

    def test_req_p_014_cloud_env_cannot_override_execution_policy_or_token_file(self):
        import cloud_config
        for key in ("GITHUB_ACTIONS", "GITHUB_TOKEN", "RELEASE_APPROVED", "PATH", "PYTHONPATH",
                    "DOCKER_HOST", "CSP_IMAGE_WEB", "M2_SERVICE_TOKEN"):
            with self.subTest(key=key), self.assertRaises(Exception):
                cloud_config.values_checked({key: "fixture"})
        cloud_config.values_checked({"POSTGRES_PASSWORD": "fixture-password", "POSTGRES_IMAGE": "fixture"})

    def test_req_d_013_cloud_accepts_workflow_smtp_configuration_and_identity_token(self):
        import cloud_config
        cloud_config.values_checked({"SMTP_HOST": "smtp.example.test", "SMTP_PORT": "587",
                                     "SMTP_FROM": "notify@example.test", "SMTP_STARTTLS": "true",
                                     "M2_WORKFLOW_POLL_MS": "30000", "M2_LEGACY_TIMEOUT_MINUTES": "1440"})
        self.assertIn("M3_IDENTITY_SERVICE_TOKEN", cloud_config.TOKENS)

    def test_req_p_014_offline_base_images_are_test_only_and_match_import_receipts(self):
        import cloud_config
        import json
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder) / "test"
            directory.mkdir(mode=0o700)
            path = directory / "base-images.env"
            path.write_text("POSTGRES_IMAGE=sha256:" + "b" * 64 + "\n")
            path.chmod(0o600)
            receipt = path.with_name(path.name + ".POSTGRES_IMAGE.proof.json")
            receipt.write_text(json.dumps({
                "reference": "registry.example/pg@sha256:" + "a" * 64,
                "platform": "linux/amd64", "imageId": "sha256:" + "c" * 64,
                "loadedImageId": "sha256:" + "b" * 64, "archiveSha256": "d" * 64}))
            receipt.chmod(0o600)
            with patch.dict(os.environ, CLOUD_OFFLINE_TEST="yes", CLOUD_OFFLINE_ENV_FILE=str(path)):
                self.assertEqual({"POSTGRES_IMAGE": "sha256:" + "b" * 64},
                                 cloud_config.offline_values("test", {"registry.example"}))
                with self.assertRaisesRegex(Exception, "OFFLINE_TEST_ONLY"):
                    cloud_config.offline_values("prod", {"registry.example"})
                with self.assertRaises(Exception):
                    cloud_config.offline_values("test", {"unknown.example"})
                path.write_text("POSTGRES_IMAGE=sha256:" + "e" * 64 + "\n")
                with self.assertRaisesRegex(Exception, "OFFLINE_IMPORT_RECEIPT_MISMATCH"):
                    cloud_config.offline_values("test", {"registry.example"})

    def test_req_p_014_explicit_registry_allowlist(self):
        module = load()
        self.assertEqual("registry.example/csp/jre:17",
                         module.image_checked("registry.example/csp/jre:17", {"registry.example"}))
        for image in ("unknown.example/jre:17", "registry.example/jre:latest", "jre:17", "a b:17"):
            with self.subTest(image=image), self.assertRaisesRegex(Exception, "UNTRUSTED_CLOUD_IMAGE"):
                module.image_checked(image, {"registry.example"})

    def test_req_p_014_real_competing_process_cannot_enter_deployment(self):
        module = load()
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "deploy.lock"
            ctx = multiprocessing.get_context("fork")
            queue = ctx.Queue()
            with module.deployment_lock(path):
                process = ctx.Process(target=competing_lock, args=(str(path), queue))
                process.start()
                process.join(5)
                self.assertEqual(0, process.exitcode)
                self.assertEqual("CLOUD_DEPLOYMENT_BUSY", queue.get(timeout=1))
            with module.deployment_lock(path):
                self.assertEqual(0o600, path.stat().st_mode & 0o777)

    def test_req_p_014_secret_file_never_accepts_world_readable_or_checkout_paths(self):
        module = load()
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "cloud.env"
            path.write_text("POSTGRES_PASSWORD=fixture-only\n")
            path.chmod(0o644)
            with self.assertRaises(Exception):
                module.secret_file(path)
            path.chmod(0o600)
            self.assertEqual(path.resolve(), module.secret_file(path))
        with self.assertRaises(Exception):
            module.secret_file(ROOT / "infra/compose/.env.example")

    def test_req_p_014_cloud_and_prod_approval_fail_before_docker(self):
        script = ROOT / "scripts/cloud-runtime.py"
        self.assertTrue(script.is_file(), "cloud runtime implementation missing")
        for cloud, expected in (("0", "CLOUD_OPT_IN_REQUIRED"), ("1", "PRODUCTION_APPROVAL_REQUIRED")):
            result = subprocess.run([sys.executable, "-B", str(script), "deploy", "prod"],
                                    env=dict(os.environ, CLOUD=cloud, APPROVED=""), capture_output=True,
                                    text=True, timeout=5)
            self.assertNotEqual(0, result.returncode)
            self.assertIn(expected, result.stderr)


if __name__ == "__main__":
    unittest.main()
