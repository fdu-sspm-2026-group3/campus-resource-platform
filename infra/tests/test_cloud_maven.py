"""REQ-P-014: private reviewed settings, real Make/Compose and CI boundaries."""
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import yaml

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "infra/tests"))
import test_cloud_ci_offline as ci

URL = "https://repo.maven.apache.org/maven2"
KEYS = ("MIRROR_URL", "TRUSTED_URLS", "SETTINGS_FILE", "CONNECT_TIMEOUT_MS",
        "READ_TIMEOUT_MS", "PHASE_TIMEOUT_SECONDS")


class CloudMavenTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.private = Path(self.temporary.name) / "test"
        self.private.mkdir(mode=0o700)
        self.settings = self.private / "settings.xml"
        self.env = {key: value for key, value in os.environ.items()
                    if not key.startswith(("CLOUD_MAVEN_", "TEST_CLOUD_MAVEN_"))}
        # Parent Make assignments must not override this fixture's explicit environment cases.
        for name in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "MAKEOVERRIDES"):
            self.env.pop(name, None)
        self.env.update(CLOUD="1", ENV="test", CLOUD_MAVEN_MIRROR_URL=URL,
                        CLOUD_MAVEN_TRUSTED_URLS=URL, CLOUD_MAVEN_SETTINGS_FILE=str(self.settings))

    def invoke(self, **changes):
        return subprocess.run(["make", "-f", "Makefile", "-f", "scripts/cloud-tools.mk",
                               "cloud-maven-prepare", "PYTHON=" + sys.executable],
                              env=self.env | changes, cwd=ROOT, capture_output=True, text=True, timeout=10)

    def module(self):
        return importlib.import_module("cloud_maven")

    def test_req_p_014_parent_test_make_preserves_explicit_fixture_environment(self):
        if os.getenv("CLOUD_MAVEN_PARENT_PROBE") == "1":
            self.assertEqual("test", os.environ["ENV"])
            self.assertIn("ENV=test", os.environ["MAKEFLAGS"])
            return
        child = dict(os.environ, CLOUD_MAVEN_PARENT_PROBE="1")
        for name in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "MAKEOVERRIDES"):
            child.pop(name, None)
        result = subprocess.run(["make", "--no-print-directory", "test-cloud-maven",
                                 "ENV=test", "PYTHON=" + sys.executable],
                                cwd=ROOT, env=child, capture_output=True, text=True, timeout=60)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("Ran 7 tests", result.stderr)
        self.assertIn("\nOK\n", result.stderr)

    def test_req_p_014_make_creates_private_exact_settings_idempotently_without_output(self):
        result = self.invoke()
        self.assertEqual(0, result.returncode, result.stderr)
        first = self.settings.read_bytes()
        self.assertEqual(0o600, self.settings.stat().st_mode & 0o777)
        self.assertIn(b"<mirrorOf>*</mirrorOf>", first)
        self.assertIn(URL.encode(), first)
        self.assertNotIn(URL, result.stdout + result.stderr)
        self.assertEqual(0, self.invoke().returncode)
        self.assertEqual(first, self.settings.read_bytes())
        with patch.dict(os.environ, self.env, clear=True):
            policy = self.module().policy("test")
        self.assertEqual("10000", policy["args"]["CSP_MAVEN_CONNECT_TIMEOUT_MS"])
        self.assertEqual("30000", policy["args"]["CSP_MAVEN_READ_TIMEOUT_MS"])
        self.assertEqual("600", policy["args"]["CSP_MAVEN_PHASE_TIMEOUT_SECONDS"])

    def test_req_p_014_untrusted_url_injection_timeout_and_production_fail_without_write(self):
        for changes in ({"CLOUD_MAVEN_MIRROR_URL": "https://unknown.example/maven"},
                        {"CLOUD_MAVEN_MIRROR_URL": "http://repo.maven.apache.org/maven2"},
                        {"CLOUD_MAVEN_MIRROR_URL": "https://user:fixture@repo.maven.apache.org/maven2"},
                        {"CLOUD_MAVEN_MIRROR_URL": URL + "?password=fixture"},
                        {"CLOUD_MAVEN_MIRROR_URL": URL + "/${env.FIXTURE}"},
                        {"CLOUD_MAVEN_READ_TIMEOUT_MS": "0"},
                        {"CLOUD_MAVEN_CONNECT_TIMEOUT_MS": "30001"},
                        {"CLOUD_MAVEN_PHASE_TIMEOUT_SECONDS": "901"},
                        {"CLOUD_MAVEN_TRUSTED_URLS": ""},
                        {"CLOUD": "0"}, {"ENV": "prod"},
                        {"CLOUD_MAVEN_SETTINGS_FILE": str(ROOT / "settings.xml")}):
            with self.subTest(fields=changes):
                result = self.invoke(**changes)
                self.assertNotEqual(0, result.returncode)
                if changes.get("ENV") == "prod":
                    self.assertIn("MAVEN_TEST_ONLY", result.stderr)
                self.assertFalse(self.settings.exists())
                self.assertNotIn("password=fixture", result.stdout + result.stderr)

    def test_req_p_014_changed_xml_mode_symlink_and_unknown_policy_cannot_enter_build(self):
        self.assertEqual(0, self.invoke().returncode)
        module = self.module()
        original = self.settings.read_bytes()
        for content in (b"<!DOCTYPE settings [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>",
                        original.replace(b"<mirrors>", b"<profiles/><mirrors>"),
                        original.replace(URL.encode(), b"https://untrusted.example/maven")):
            self.settings.write_bytes(content)
            with patch.dict(os.environ, self.env, clear=True), self.assertRaises(Exception):
                module.policy("test")
        self.settings.write_bytes(original)
        self.settings.chmod(0o644)
        with patch.dict(os.environ, self.env, clear=True), self.assertRaises(Exception):
            module.policy("test")
        self.settings.chmod(0o600)
        link = self.private / "link.xml"
        link.symlink_to(self.settings)
        for changes in ({"CLOUD_MAVEN_SETTINGS_FILE": str(link)},
                        {"CLOUD_MAVEN_OPTS": "-Dfixture=unsafe"}):
            with patch.dict(os.environ, self.env | changes, clear=True), self.assertRaises(Exception):
                module.policy("test")
        with patch.dict(os.environ, self.env, clear=True), self.assertRaisesRegex(Exception, "MAVEN_TEST_ONLY"):
            module.policy("prod")

    def test_req_p_014_default_central_and_source_scoped_cache_preserve_oci_contexts(self):
        module = self.module()
        default = {key: value for key, value in self.env.items() if not key.startswith("CLOUD_MAVEN_")}
        with patch.dict(os.environ, default, clear=True):
            policy = module.policy("test")
            model = module.apply({"services": {"d-identity": {"build": {
                "context": str(ROOT), "dockerfile": "infra/docker/service.Dockerfile",
                "args": {"MAVEN_IMAGE": "csp-offline-maven-image"},
                "additional_contexts": {"csp-offline-maven-image": "oci-layout:///fixture@sha256:" + "a" * 64}}},
                "web": {"build": {"args": {"NODE_IMAGE": "fixture"}}}}}, policy)
        self.assertFalse(policy.get("settings"))
        args = model["services"]["d-identity"]["build"]["args"]
        self.assertEqual("30000", args["CSP_MAVEN_READ_TIMEOUT_MS"])
        self.assertIn("csp-offline-maven-image", model["services"]["d-identity"]["build"]["additional_contexts"])
        self.assertNotIn("CSP_MAVEN_READ_TIMEOUT_MS", model["services"]["web"]["build"]["args"])
        self.assertEqual(0, self.invoke().returncode)
        with patch.dict(os.environ, self.env, clear=True):
            reviewed = module.policy("test")
            config = module.apply({"services": {"d-identity": {"build": {"args": {"MAVEN_IMAGE": "fixture"}}}}},
                                  reviewed)
        self.assertNotEqual(policy["args"]["CSP_MAVEN_CACHE_SCOPE"], reviewed["args"]["CSP_MAVEN_CACHE_SCOPE"])
        private = self.private / "compose.json"
        private.write_text(json.dumps(config))
        result = subprocess.run(["docker", "compose", "-f", str(private), "config", "--format", "json"],
                                cwd=ROOT, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        actual = json.loads(result.stdout)
        self.assertEqual(str(self.settings), actual["secrets"]["csp_maven_settings"]["file"])
        self.assertEqual("csp_maven_settings", actual["services"]["d-identity"]["build"]["secrets"][0]["source"])
        self.assertNotIn(URL, result.stdout)

    def test_req_p_014_runtime_validates_maven_before_watch_and_adds_policy_to_frozen_model(self):
        script = (ROOT / "scripts/cloud-runtime.py").read_text()
        self.assertLess(script.index('policy(environment)'), script.index('with watches as hook'))
        self.assertIn("maven_apply(model", script)
        java = (ROOT / "infra/docker/service.Dockerfile").read_text()
        self.assertIn("id=csp_maven_settings", java)
        self.assertIn("sharing=locked", java)
        self.assertNotIn("maven-build.sh go-offline", java)
        self.assertIn("maven-build.sh package", java)
        shell = (ROOT / "infra/docker/maven-build.sh").read_text()
        for expected in ("aether.connector.connectTimeout", "aether.connector.requestTimeout",
                         "maven.resolver.transport=native", "aether.connector.http.retryHandler.count",
                         "timeout", "CSP_MAVEN_PHASE_TIMEOUT_SECONDS"):
            self.assertIn(expected, shell)
        self.assertNotIn("|| true", shell)
        self.assertNotIn("set -x", shell)


class MavenCITest(unittest.TestCase):
    def setUp(self):
        self.fixture = ci.CloudCIOfflineTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.tearDown)
        self.child = self.fixture.child
        self.repo = self.fixture.repo
        self.capture = self.fixture.capture
        self.invoke = self.fixture.invoke
        for key in list(self.child):
            if key.startswith(("CLOUD_MAVEN_", "TEST_CLOUD_MAVEN_")):
                self.child.pop(key)
        self.child["CLOUD_MAVEN_SETTINGS_FILE"] = "/stale/prod/settings.xml"
        runtime = self.repo / "scripts/cloud-runtime.py"
        runtime.write_text("import json,os\nfrom pathlib import Path\n"
                           "Path(os.environ['CI_CAPTURE']).write_text(json.dumps("
                           "{k:v for k,v in os.environ.items() if k.startswith('CLOUD_MAVEN_')}))\n")

    def test_req_p_014_maven_ci_clears_stale_and_maps_only_explicit_test_policy(self):
        params = dict(zip(KEYS, (URL, URL, "/private/test/settings.xml", "5000", "20000", "600")))
        result = self.invoke(**{"TEST_CLOUD_MAVEN_" + key: value for key, value in params.items()})
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual({"CLOUD_MAVEN_" + key: value for key, value in params.items()},
                         json.loads(self.capture.read_text()))
        self.assertEqual(0, self.invoke().returncode)
        self.assertEqual({}, json.loads(self.capture.read_text()))
        step = yaml.load((ROOT / "infra/ci/cloud-deploy-test-step.yml").read_text(), Loader=yaml.BaseLoader)
        for key in KEYS:
            name = "TEST_CLOUD_MAVEN_" + key
            self.assertEqual("${{ vars." + name + " }}", step["env"][name])


if __name__ == "__main__":
    unittest.main()
