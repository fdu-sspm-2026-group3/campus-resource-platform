"""验证生产配置保留发布身份与审核摘要，并重建限定 GitHub 的认证配置。"""
import contextlib
import io
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
import cloud_config


class CloudReleaseContextTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.private = Path(self.temporary.name).resolve() / "prod"
        self.private.mkdir(mode=0o700)
        self.envfile = self.private / "cloud.env"
        self.tokenfile = self.private / "tokens.env"
        self.envfile.write_text("POSTGRES_PASSWORD=fixture-long-password-12345678\n"
                                "CLOUD_TRUSTED_REGISTRIES=registry.example\n"
                                "POSTGRES_IMAGE=registry.example/postgres:16\n")
        self.tokenfile.write_text("")
        self.envfile.chmod(0o600)
        self.tokenfile.chmod(0o600)
        self.context = {
            "PATH": os.environ["PATH"], "HOME": os.environ["HOME"],
            "CLOUD_ENV_FILE": str(self.envfile), "CLOUD_TOKEN_ENV_FILE": str(self.tokenfile),
            "RELEASE_REGISTRY_USER": "fixture-reader",
            "RELEASE_MANIFEST_SHA256": "sha256:" + "a" * 64,
            "RELEASE_RUN_ID": "123", "VERSION": "v1.2.3", "GH_TOKEN": "fixture-private-token",
            "GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "http.extraheader",
            "GIT_CONFIG_VALUE_0": "unsafe-authentication",
            "RELEASE_COMPOSE_FILES": "unsafe", "RELEASE_ENV_FILE": "unsafe",
            "PYTHONPATH": "unsafe", "BASH_ENV": "unsafe",
        }

    def configure(self, **overrides):
        captured = io.StringIO()
        with patch.dict(os.environ, dict(self.context, **overrides), clear=True), \
                patch.object(cloud_config, "key_directories",
                             return_value=(self.private / "rsa", self.private / "receipts")), \
                contextlib.redirect_stdout(captured):
            child, _, _ = cloud_config.configuration("prod")
        self.assertEqual("", captured.getvalue())
        return child

    def test_req_p_015_registry_and_reviewed_manifest_reach_production_child(self):
        child = self.configure()
        for key in ("RELEASE_REGISTRY_USER", "RELEASE_MANIFEST_SHA256", "VERSION", "RELEASE_RUN_ID"):
            self.assertEqual(self.context[key], child.get(key), key)
        for key in ("PYTHONPATH", "BASH_ENV", "RELEASE_COMPOSE_FILES", "RELEASE_ENV_FILE"):
            self.assertNotIn(key, child)
        self.assertEqual("prod", child["POSTGRES_DB_SUFFIX"])

    def test_req_p_015_git_credentials_are_rebuilt_for_github_without_secret_literals(self):
        child = self.configure()
        self.assertEqual("2", child.get("GIT_CONFIG_COUNT"))
        self.assertEqual("credential.helper", child["GIT_CONFIG_KEY_0"])
        self.assertEqual("", child["GIT_CONFIG_VALUE_0"])
        self.assertEqual("credential.https://github.com.helper", child["GIT_CONFIG_KEY_1"])
        self.assertIn("$GH_TOKEN", child["GIT_CONFIG_VALUE_1"])
        self.assertNotIn(self.context["GH_TOKEN"], child["GIT_CONFIG_VALUE_1"])
        self.assertNotIn("unsafe-authentication", repr(child))
        self.assertEqual("0", child["GIT_TERMINAL_PROMPT"])

    def test_req_p_015_github_action_token_and_empty_optional_review_are_compatible(self):
        child = self.configure(GH_TOKEN="", GITHUB_TOKEN="fixture-actions-token",
                               RELEASE_MANIFEST_SHA256="", RELEASE_REGISTRY_USER="")
        self.assertEqual("fixture-actions-token", child.get("GH_TOKEN"))
        self.assertNotIn("RELEASE_MANIFEST_SHA256", child)
        self.assertNotIn("RELEASE_REGISTRY_USER", child)

    def test_req_p_015_invalid_release_context_is_rejected_without_echoing_values(self):
        for key, value in (("RELEASE_REGISTRY_USER", "user\nprivate-token"),
                           ("RELEASE_MANIFEST_SHA256", "private-token")):
            with self.subTest(key=key):
                with self.assertRaisesRegex(Exception, "INVALID_CLOUD_RELEASE_CONTEXT") as failure:
                    self.configure(**{key: value})
                self.assertNotIn(value, str(failure.exception))
        self.envfile.write_text(self.envfile.read_text() + "RELEASE_MANIFEST_SHA256=unsafe\n")
        with self.assertRaisesRegex(Exception, "INVALID_CLOUD_ENV_FILE"):
            self.configure()


if __name__ == "__main__":
    unittest.main()
