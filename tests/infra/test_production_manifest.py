"""Real Git ancestry and immutable image proofs; only container metadata is a fixture."""
import hashlib
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class ManifestTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("release_manifest")
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.git("init", "-b", "main")
        self.git("config", "user.name", "Release Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        (self.root / "source.txt").write_text("original")
        self.git("add", ".")
        self.git("commit", "-m", "fixture")
        self.commit = self.git("rev-parse", "HEAD").strip()
        self.git("remote", "add", "origin", "https://github.com/fdu-sspm-2026-group3/campus-resource-platform.git")
        self.git("update-ref", "refs/remotes/origin/main", "HEAD")
        self.git("tag", "v1.2.3")
        prefix = "ghcr.io/fdu-sspm-2026-group3/campus-resource-platform/"
        self.data = {"schemaVersion": 1, "repository": "fdu-sspm-2026-group3/campus-resource-platform",
                     "version": "v1.2.3", "commit": self.commit, "runId": 123,
                     "images": {s: prefix + s + "@sha256:" + hashlib.sha256(s.encode()).hexdigest()
                                for s in ("d-identity", "d-space", "d-notify", "m1-seat", "m2-room", "m3-ticket", "web")}}

    def tearDown(self):
        if hasattr(self, "temporary"):
            self.temporary.cleanup()

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, stderr=subprocess.DEVNULL, text=True)

    def test_req_p_032_manifest_matches_real_main_tag_and_all_seven_immutable_images(self):
        self.assertEqual(self.commit, self.mod.source(self.root, "v1.2.3", checkout=True))
        self.assertEqual(self.data, self.mod.validate(self.root, self.data, "v1.2.3", 123))

    def test_req_p_032_tag_outside_main_is_rejected(self):
        self.git("checkout", "-b", "side")
        (self.root / "source.txt").write_text("unmerged")
        self.git("commit", "-am", "side")
        self.git("tag", "v2.0.0")
        self.git("checkout", "main")
        with self.assertRaisesRegex(self.mod.ReleaseError, "RELEASE_NOT_FROM_MAIN"):
            self.mod.source(self.root, "v2.0.0")

    def test_req_p_032_dirty_checkout_and_wrong_origin_are_rejected(self):
        (self.root / "source.txt").write_text("modified")
        with self.assertRaisesRegex(self.mod.ReleaseError, "DIRTY_RELEASE_SOURCE"):
            self.mod.source(self.root, "v1.2.3", checkout=True)
        self.git("checkout", "--", "source.txt")
        self.git("remote", "set-url", "origin", "https://github.com/other/repository.git")
        with self.assertRaisesRegex(self.mod.ReleaseError, "WRONG_RELEASE_REPOSITORY"):
            self.mod.source(self.root, "v1.2.3")

    def test_req_p_032_checkout_must_equal_tag_for_publication(self):
        (self.root / "source.txt").write_text("new main")
        self.git("commit", "-am", "new main")
        self.git("update-ref", "refs/remotes/origin/main", "HEAD")
        with self.assertRaisesRegex(self.mod.ReleaseError, "RELEASE_CHECKOUT_MISMATCH"):
            self.mod.source(self.root, "v1.2.3", checkout=True)

    def test_req_p_032_manifest_rejects_revision_run_service_or_mutable_reference_changes(self):
        mutations = [
            lambda d: d.update(commit="0" * 40),
            lambda d: d.update(runId=456),
            lambda d: d["images"].pop("web"),
            lambda d: d["images"].update(web="ghcr.io/fdu-sspm-2026-group3/campus-resource-platform/web:v1.2.3"),
            lambda d: d.update(repository="other/repository"),
        ]
        for mutate in mutations:
            with self.subTest(mutation=str(mutate)):
                data = json.loads(json.dumps(self.data))
                mutate(data)
                with self.assertRaises(self.mod.ReleaseError):
                    self.mod.validate(self.root, data, "v1.2.3", 123)

    def test_req_p_032_invalid_version_does_not_become_a_git_option(self):
        for version in ("--help", "v1.2.3;touch bad", "../v1.2.3", "local"):
            with self.subTest(version=version), self.assertRaisesRegex(self.mod.ReleaseError, "RELEASE_VERSION_REQUIRED"):
                self.mod.source(self.root, version)

    def test_req_p_032_pulled_image_must_match_digest_revision_version_and_repository(self):
        image = {"RepoDigests": [self.data["images"]["web"]], "Config": {"Labels": {
            "org.opencontainers.image.source": "https://github.com/" + self.data["repository"],
            "org.opencontainers.image.revision": self.commit, "org.opencontainers.image.version": "v1.2.3"}}}
        self.mod.validate_image(self.data, "web", image)
        for field in ("source", "revision", "version"):
            bad = json.loads(json.dumps(image))
            bad["Config"]["Labels"]["org.opencontainers.image." + field] = "wrong"
            with self.subTest(field=field), self.assertRaises(self.mod.ReleaseError):
                self.mod.validate_image(self.data, "web", bad)
        image["RepoDigests"] = []
        with self.assertRaises(self.mod.ReleaseError):
            self.mod.validate_image(self.data, "web", image)


if __name__ == "__main__":
    unittest.main()
