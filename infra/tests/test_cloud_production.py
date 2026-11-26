"""REQ-P-014: actual cloud render uses original production validator and immutable images."""
import copy
import importlib
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class CloudProductionTest(unittest.TestCase):
    def render(self, override=None, postgres="registry.example/postgres:16"):
        script = ROOT / "scripts/cloud-production.py"
        self.assertTrue(script.is_file(), "cloud production adapter missing")
        import importlib.util
        spec = importlib.util.spec_from_file_location("cloud_production", script)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        manifest = {"commit": "c" * 40, "version": "v1.2.3", "images": {
            name: "ghcr.io/fdu-sspm-2026-group3/campus-resource-platform/" + name + "@sha256:" + "a" * 64
            for name in (*importlib.import_module("cloud_config").APPS, "web")}}
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            env_file = directory / "cloud.env"
            env_file.write_text("POSTGRES_PASSWORD=fixture-only-never-live-password\n")
            files = [ROOT / ("infra/compose/docker-compose." + name + ".yml")
                     for name in ("base", "prod", "cloud", "cloud-prod")]
            if override:
                path = directory / "override.json"
                path.write_text(json.dumps(override))
                files.append(path)
            child = dict(POSTGRES_IMAGE=postgres,
                         CLOUD_TRUSTED_REGISTRIES="registry.example",
                         CLOUD_WEB_BIND=".".join(("127", "0", "0", "1")),
                         M2_SERVICE_TOKEN="fixture.payload.proof",
                         D_NOTIFY_M1_TOKEN="notify.payload.proof")
            with patch.dict(os.environ, child):
                return module.render(ROOT, env_file, files, manifest)

    def test_req_p_014_cloud_pg_source_and_tokens_survive_trusted_render(self):
        model = self.render()
        self.assertEqual("registry.example/postgres:16", model["services"]["postgres"]["image"])
        self.assertEqual("fixture.payload.proof", model["services"]["m2-room"]["environment"]["M2_SERVICE_TOKEN"])
        self.assertEqual("notify.payload.proof", model["services"]["m1-seat"]["environment"]["D_NOTIFY_M1_TOKEN"])
        for name, service in model["services"].items():
            self.assertNotIn("build", service)
            if name not in ("web", "postgres"):
                self.assertEqual("c" * 40, service["environment"]["GIT_COMMIT_ID"])
                self.assertEqual("main", service["environment"]["GIT_COMMIT_BRANCH"])
                self.assertEqual("v1.2.3", service["environment"]["INFO_APP_RELEASE"])

    def test_req_p_014_original_production_source_override_rejection_is_retained(self):
        for change in ({"entrypoint": ["sh"]}, {"privileged": True},
                       {"environment": {"JAVA_TOOL_OPTIONS": "-javaagent:/tmp/fixture.jar"}},
                       {"volumes": [{"type": "bind", "source": "/tmp/app.jar", "target": "/app/app.jar"}]}):
            with self.subTest(change=change), self.assertRaises(Exception):
                self.render({"services": {"m1-seat": change}})

    def test_req_p_014_cloud_adapter_rejects_untrusted_pg_before_compose(self):
        script = ROOT / "scripts/cloud-production.py"
        self.assertTrue(script.is_file(), "cloud production adapter missing")
        with self.assertRaises(Exception):
            self.render(postgres="unknown.example/pg:16")


if __name__ == "__main__":
    unittest.main()
