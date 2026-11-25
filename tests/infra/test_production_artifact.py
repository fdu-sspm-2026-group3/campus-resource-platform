"""Provenance logic runs against real Git and exact ZIP bytes; API transport is an external fixture."""
import copy
import hashlib
import importlib
import io
import json
import sys
import unittest
import zipfile
from pathlib import Path
import test_production_manifest as fixtures

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class ArtifactTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("release_artifact")
        self.fixture = fixtures.ManifestTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.tearDown)
        self.data = self.fixture.data
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("release-manifest.json", json.dumps(self.data))
        self.archive = buffer.getvalue()
        repository = {"id": 19, "full_name": self.data["repository"]}
        self.run = {"id": 123, "repository": repository, "head_repository": repository,
                    "head_sha": self.fixture.commit, "path": ".github/workflows/ci.yml", "event": "push"}
        self.jobs = {"jobs": [{"name": "发布标签镜像", "conclusion": "success"},
                              {"name": "质量门禁", "conclusion": "success"}]}
        self.artifact = {"id": 99, "name": "csp-release-v1.2.3", "expired": False,
                         "digest": "sha256:" + hashlib.sha256(self.archive).hexdigest(),
                         "workflow_run": {"id": 123, "repository_id": 19, "head_repository_id": 19,
                                          "head_sha": self.fixture.commit}}
        self.calls = []

    def request(self, path, binary=False):
        self.calls.append((path, binary))
        if path.endswith("/99/zip"):
            return self.archive
        if "/actions/runs?" in path:
            return {"workflow_runs": [self.run]}
        if "/123/jobs?" in path:
            return self.jobs
        if "/123/artifacts?" in path:
            return {"artifacts": [self.artifact]}
        if path.endswith("/runs/123"):
            return self.run
        raise AssertionError("unexpected API route")

    def trusted(self, run=123):
        return self.mod.trusted(self.fixture.root, "v1.2.3", run_id=run, request=self.request)

    def test_req_p_032_only_matching_successful_ci_archive_is_trusted(self):
        self.assertEqual(self.data, self.trusted())
        self.assertTrue(any(binary for _, binary in self.calls))
        self.assertEqual(self.data, self.trusted(None))

    def test_req_p_032_pr_fork_wrong_workflow_or_commit_is_rejected(self):
        for field, value in (("event", "pull_request"), ("head_sha", "0" * 40), ("path", ".github/workflows/other.yml")):
            with self.subTest(field=field):
                original = copy.deepcopy(self.run)
                self.run[field] = value
                with self.assertRaises(self.mod.ReleaseError):
                    self.trusted()
                self.run = original
        self.run["head_repository"] = {"id": 99, "full_name": "attacker/fork"}
        with self.assertRaises(self.mod.ReleaseError):
            self.trusted()

    def test_req_p_032_unsuccessful_or_missing_publication_gate_is_rejected(self):
        for jobs in ({"jobs": []}, {"jobs": [{"name": "发布标签镜像", "conclusion": "failure"}]},
                     {"jobs": [{"name": "发布标签镜像", "conclusion": "success"},
                               {"name": "质量门禁", "conclusion": "failure"}]}):
            self.jobs = jobs
            with self.assertRaises(self.mod.ReleaseError):
                self.trusted()

    def test_req_p_032_expired_wrong_source_or_tampered_archive_is_rejected(self):
        original = copy.deepcopy(self.artifact)
        for field, value in (("expired", True), ("digest", "sha256:" + "0" * 64), ("name", "another-release")):
            self.artifact = copy.deepcopy(original)
            self.artifact[field] = value
            with self.subTest(field=field), self.assertRaises(self.mod.ReleaseError):
                self.trusted()
        self.artifact = original
        self.artifact["workflow_run"]["head_sha"] = "0" * 40
        with self.assertRaises(self.mod.ReleaseError):
            self.trusted()

    def test_req_p_032_archive_cannot_substitute_a_different_manifest_even_with_a_valid_zip_hash(self):
        bad = copy.deepcopy(self.data)
        bad["commit"] = "0" * 40
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as archive:
            archive.writestr("release-manifest.json", json.dumps(bad))
        self.archive = buffer.getvalue()
        self.artifact["digest"] = "sha256:" + hashlib.sha256(self.archive).hexdigest()
        with self.assertRaises(self.mod.ReleaseError):
            self.trusted()


if __name__ == "__main__":
    unittest.main()
