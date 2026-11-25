"""Publisher uses a real tagged Git archive; registry/CI transport is a fixture."""
import copy
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import patch
import uuid
import test_production_manifest as fixtures

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class PublisherTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("publish_release")
        self.fixture = fixtures.ManifestTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.tearDown)
        root = self.fixture.root
        (root / "infra/docker").mkdir(parents=True)
        for name in ("service", "web"):
            (root / ("infra/docker/" + name + ".Dockerfile")).write_text("FROM scratch\nCOPY source.txt /source.txt\n")
        (root / ".gitignore").write_text("ignored.bin\n")
        self.fixture.git("add", ".")
        self.fixture.git("commit", "-m", "fixture dockerfiles")
        self.fixture.git("update-ref", "refs/remotes/origin/main", "HEAD")
        self.fixture.git("tag", "v1.2.4")
        self.data = copy.deepcopy(self.fixture.data)
        self.data.update(version="v1.2.4", commit=self.fixture.git("rev-parse", "HEAD").strip())
        (root / "ignored.bin").write_text("not part of release source")
        self.output = root.parent / ("publisher-manifest-" + uuid.uuid4().hex + ".json")
        self.addCleanup(lambda: self.output.unlink(missing_ok=True))
        self.env = patch.dict(os.environ, GITHUB_ACTIONS="true", GITHUB_EVENT_NAME="push",
            GITHUB_REF="refs/tags/v1.2.4", GITHUB_REPOSITORY=self.data["repository"],
            GITHUB_SHA=self.data["commit"], GITHUB_RUN_ID="123", GITHUB_JOB="publish-images",
            GITHUB_ACTOR="fixture-user")
        self.env.start()
        self.addCleanup(self.env.stop)
        self.calls = []
        self.bad_image = False
        self.api = type("ApiFixture", (), {"token": "fixture-private-token", "request": self.request})()

    def request(self, path, binary=False):
        if path.endswith("/runs/123"):
            repository = {"full_name": self.data["repository"]}
            return {"id": 123, "repository": repository, "head_repository": repository, "event": "push",
                    "path": ".github/workflows/ci.yml", "head_sha": self.data["commit"]}
        if "/jobs?" in path:
            return {"jobs": [{"name": "质量门禁", "conclusion": "success"},
                             {"name": "发布标签镜像", "status": "in_progress", "conclusion": None}]}
        raise AssertionError("unexpected CI route")

    def runner(self, arguments, environment=None, input_text=None, timeout=900):
        self.calls.append(list(arguments))
        self.assertNotIn(self.api.token, arguments)
        if arguments[1] == "login":
            self.assertTrue(input_text == self.api.token)
        if arguments[1] == "build":
            archive = Path(arguments[-1])
            self.assertNotEqual(self.fixture.root, archive)
            self.assertEqual("original", (archive / "source.txt").read_text())
            self.assertFalse((archive / "ignored.bin").exists())
            self.assertFalse((archive / ".git").exists())
        if arguments[1:3] == ["image", "inspect"]:
            name = arguments[-1].rsplit("/", 1)[-1].split(":")[0]
            return json.dumps([{"RepoDigests": [self.data["images"][name]], "Config": {"Labels": {
                "org.opencontainers.image.source": "https://github.com/" + self.data["repository"],
                "org.opencontainers.image.version": self.data["version"],
                "org.opencontainers.image.revision": "wrong" if self.bad_image else self.data["commit"]}}}])
        return ""

    def publish(self):
        return self.mod.publish(self.fixture.root, "v1.2.4", self.output, api=self.api,
                                run_command=self.runner, refresh_source=lambda root, version: None)

    def test_req_p_032_publisher_archives_exact_tag_builds_seven_and_records_immutable_references(self):
        self.publish()
        self.assertEqual(self.data, json.loads(self.output.read_text()))
        self.assertEqual(7, len([call for call in self.calls if call[1] == "build"]))
        self.assertEqual(7, len([call for call in self.calls if call[1] == "push"]))
        self.assertEqual(0o600, self.output.stat().st_mode & 0o777)

    def test_req_p_032_local_or_mismatched_ci_context_cannot_publish(self):
        for name, value in (("GITHUB_ACTIONS", "false"), ("GITHUB_SHA", "0" * 40),
                            ("GITHUB_REF", "refs/heads/main"), ("GITHUB_JOB", "other")):
            with self.subTest(name=name), patch.dict(os.environ, {name: value}):
                with self.assertRaises(self.mod.ReleaseError):
                    self.publish()
                self.assertEqual([], self.calls)
                self.assertFalse(self.output.exists())

    def test_req_p_032_wrong_built_image_metadata_cannot_produce_a_manifest(self):
        self.bad_image = True
        with self.assertRaises(self.mod.ReleaseError):
            self.publish()
        self.assertFalse(self.output.exists())

    def test_req_p_032_exact_archive_and_labels_also_build_in_real_docker_without_publication(self):
        original = self.runner
        local = "csp-release-build-fixture:" + uuid.uuid4().hex
        built = False
        def runner(arguments, environment=None, input_text=None, timeout=900):
            nonlocal built
            if arguments[1] == "build" and not built:
                actual = list(arguments)
                actual[actual.index("-t") + 1] = local
                result = subprocess.run(actual, env=environment, capture_output=True, text=True, timeout=60)
                self.assertEqual(0, result.returncode, result.stderr)
                built = True
                image = json.loads(subprocess.check_output(["docker", "image", "inspect", local], text=True))[0]
                labels = image["Config"]["Labels"]
                self.assertEqual(self.data["commit"], labels["org.opencontainers.image.revision"])
                self.assertEqual(self.data["version"], labels["org.opencontainers.image.version"])
            return original(arguments, environment, input_text, timeout)
        try:
            self.mod.publish(self.fixture.root, "v1.2.4", self.output, api=self.api, run_command=runner,
                             refresh_source=lambda root, version: None)
            self.assertTrue(built)
        finally:
            if built:
                self.assertTrue(local.startswith("csp-release-build-fixture:"))
                subprocess.run(["docker", "image", "rm", local], capture_output=True, check=True)


if __name__ == "__main__":
    unittest.main()
