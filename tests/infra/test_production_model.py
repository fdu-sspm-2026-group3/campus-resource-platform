"""Render real Docker Compose models and reject production source/configuration overrides."""
import copy
import importlib
import json
from pathlib import Path
import sys
import unittest
import test_production_manifest as fixtures

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class ModelTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("production_model")
        self.fixture = fixtures.ManifestTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.tearDown)
        self.env_file = self.fixture.root / "fixture.env"
        self.env_file.write_text((ROOT / "infra/compose/.env.example").read_text().replace(
            "POSTGRES_DB_SUFFIX=dev", "POSTGRES_DB_SUFFIX=prod"))
        self.files = [ROOT / "infra/compose/docker-compose.base.yml", ROOT / "infra/compose/docker-compose.prod.yml"]

    def render(self, override=None):
        files = list(self.files)
        if override is not None:
            path = self.fixture.root / "override.json"
            path.write_text(json.dumps(override))
            files.append(path)
        return self.mod.render(ROOT, self.env_file, files, self.fixture.data)

    def test_req_p_032_real_model_pins_all_images_and_injects_the_verified_source(self):
        model = self.render()
        for name, reference in self.fixture.data["images"].items():
            self.assertEqual(reference, model["services"][name]["image"])
            self.assertNotIn("build", model["services"][name])
            if name != "web":
                env = model["services"][name]["environment"]
                self.assertEqual(self.fixture.commit, env["GIT_COMMIT_ID"])
                self.assertEqual("main", env["GIT_COMMIT_BRANCH"])
                self.assertEqual("v1.2.3", env["INFO_APP_RELEASE"])

    def test_req_p_032_local_binary_build_entrypoint_and_privileged_overrides_are_rejected(self):
        overrides = [
            {"volumes": [{"type": "bind", "source": "/tmp/fixture.jar", "target": "/app/app.jar", "read_only": True}]},
            {"build": {"context": str(ROOT), "dockerfile": "infra/docker/service.Dockerfile"}},
            {"command": ["sh", "-c", "exit 0"]}, {"entrypoint": ["sh"]}, {"privileged": True},
            {"environment": {"JAVA_TOOL_OPTIONS": "-javaagent:/tmp/fixture.jar"}},
        ]
        for override in overrides:
            with self.subTest(override=list(override)), self.assertRaises(self.mod.ReleaseError):
                self.render({"services": {"m1-seat": override}})

    def test_req_p_032_cross_environment_ports_database_or_image_are_rejected(self):
        overrides = [
            {"ports": ["18081:8080"]},
            {"environment": {"DB_NAME": "db_m1_dev"}},
            {"image": "local/application:latest"},
            {"environment": {"SPRING_PROFILES_ACTIVE": "dev"}},
        ]
        for override in overrides:
            with self.subTest(override=list(override)), self.assertRaises(self.mod.ReleaseError):
                self.render({"services": {"m1-seat": override}})

    def test_req_p_032_dedicated_readonly_identity_secret_mounts_remain_supported(self):
        mounts = [{"type": "bind", "source": str(self.fixture.root / name), "target": target,
                   "read_only": True, "bind": {"create_host_path": False}}
                  for name, target in (("rsa", "/home/csp/.csp/identity"),
                                       ("receipts", "/home/csp/.csp/identity-receipts"))]
        model = self.render({"services": {"d-identity": {"volumes": mounts}}})
        self.assertEqual(2, len(model["services"]["d-identity"]["volumes"]))

    def test_req_p_032_configuration_cannot_add_a_sidecar_or_shared_database_volume(self):
        for override in ({"services": {"unreviewed": {"image": "busybox"}}},
                         {"volumes": {"pgdata": {"name": "csp-dev-pgdata"}}}):
            with self.subTest(override=list(override)), self.assertRaises(self.mod.ReleaseError):
                self.render(override)


if __name__ == "__main__":
    unittest.main()
