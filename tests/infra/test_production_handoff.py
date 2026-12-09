"""用真实 Git 版本及 CI 传输夹具验证发布交接与回退筛选。"""
import copy
import hashlib
import importlib
import io
import json
from pathlib import Path
import subprocess
import unittest
import zipfile
import test_production_artifact as artifacts


class HandoffTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("release_handoff")
        self.fixture = artifacts.ArtifactTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.fixture.tearDown)
        self.root = self.fixture.fixture.repo
        self.manifests = {}
        self.runs = {}
        self.archives = {}
        self.calls = []
        self.git("remote", "add", "origin", "https://github.com/" + self.fixture.data["repository"] + ".git")
        for service in self.fixture.data["images"]:
            if service == "web":
                continue
            path = self.root / "services" / service / "src/main/resources/db/migration"
            path.mkdir(parents=True, exist_ok=True)
            (path / "V1__init.sql").write_text("CREATE TABLE IF NOT EXISTS item(id BIGINT);\n")
            (path / "R__seed.sql").write_text("INSERT INTO item VALUES(1) ON CONFLICT DO NOTHING;\n")
        self.git("add", ".")
        self.git("commit", "-m", "migration fixture")
        self.record("v2.0.0", 200)

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True,
                                       stderr=subprocess.DEVNULL).strip()

    def record(self, version, run_id):
        self.git("update-ref", "refs/remotes/origin/main", "HEAD")
        self.git("tag", version)
        data = copy.deepcopy(self.fixture.data)
        data.update(version=version, commit=self.git("rev-parse", "HEAD"), runId=run_id)
        self.manifests[version] = data
        run = copy.deepcopy(self.fixture.run)
        run.update(id=run_id, head_sha=data["commit"])
        self.runs[run_id] = run
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, "w") as bundle:
            bundle.writestr("release-manifest.json", json.dumps(data))
        self.archives[run_id] = archive.getvalue()

    def request(self, path, binary=False):
        self.calls.append(path)
        if "/actions/artifacts/" in path:
            run_id = int(path.split("/actions/artifacts/")[1].split("/")[0])
            return self.archives[run_id]
        run_id = int(path.split("/actions/runs/")[1].split("/")[0])
        if "/jobs?" in path:
            return {"jobs": [{"name": name, "conclusion": "success"}
                             for name in ("质量门禁", "发布标签镜像")]}
        if "/artifacts?" in path:
            data = next(row for row in self.manifests.values() if row["runId"] == run_id)
            item = copy.deepcopy(self.fixture.artifact)
            item.update(id=run_id, name="csp-release-" + data["version"],
                        digest="sha256:" + hashlib.sha256(self.archives[run_id]).hexdigest())
            item["workflow_run"].update(id=run_id, head_sha=data["commit"])
            return {"artifacts": [item]}
        return self.runs[run_id]

    def build(self, rollback=False):
        return self.mod.build(self.root, "v2.0.1" if rollback else "v2.0.0",
                              201 if rollback else 200,
                              "v2.0.0" if rollback else None,
                              200 if rollback else None, request=self.request)

    def next_version(self):
        (self.root / "release-note.md").write_text("应用改动\n")
        self.git("add", ".")
        self.git("commit", "-m", "next application")
        self.record("v2.0.1", 201)

    def test_req_p_032_handoff_contains_verified_manifest_and_reproducible_digest(self):
        result = self.build()
        self.assertEqual(self.manifests["v2.0.0"], result["release"]["manifest"])
        raw = json.dumps(self.manifests["v2.0.0"], sort_keys=True, separators=(",", ":")).encode()
        self.assertEqual("sha256:" + hashlib.sha256(raw).hexdigest(),
                         result["release"]["manifestSha256"])
        self.assertEqual(12, len(result["release"]["migrations"]))
        self.assertIsNone(result["rollback"])
        self.assertTrue(any("/zip" in path for path in self.calls))

    def test_req_p_032_distinct_application_versions_with_identical_migrations_allow_rollback(self):
        self.next_version()
        result = self.build(True)
        self.assertEqual("v2.0.0", result["rollback"]["manifest"]["version"])
        self.assertNotEqual(result["release"]["manifest"]["commit"],
                            result["rollback"]["manifest"]["commit"])
        self.assertEqual(result["release"]["migrations"], result["rollback"]["migrations"])

    def test_req_p_032_added_changed_deleted_and_symlink_migrations_reject_rollback(self):
        path = self.root / "services/m1-seat/src/main/resources/db/migration/V1__init.sql"
        mutations = ("added", "changed", "deleted", "symlink")
        for index, mutation in enumerate(mutations):
            with self.subTest(mutation=mutation):
                self.git("reset", "--hard", "v2.0.0")
                if mutation == "added":
                    (path.parent / "V2__extra.sql").write_text("SELECT 1;\n")
                elif mutation == "changed":
                    path.write_text("SELECT 2;\n")
                elif mutation == "deleted":
                    path.unlink()
                else:
                    path.unlink()
                    path.symlink_to("/tmp/other.sql")
                self.git("add", ".")
                self.git("commit", "-m", mutation)
                version, run_id = "v3.0." + str(index), 300 + index
                self.record(version, run_id)
                with self.assertRaises(self.mod.ReleaseError):
                    self.mod.build(self.root, version, run_id, "v2.0.0", 200, request=self.request)
                self.git("clean", "-fd")

    def test_req_p_032_wrong_ci_source_and_modified_archive_cannot_be_handed_off(self):
        self.runs[200]["head_sha"] = "0" * 40
        with self.assertRaises(self.mod.ReleaseError):
            self.build()
        self.runs[200]["head_sha"] = self.manifests["v2.0.0"]["commit"]
        self.archives[200] = b"invalid archive"
        with self.assertRaises(self.mod.ReleaseError):
            self.build()

    def test_req_p_032_incomplete_migrations_cannot_claim_rollback_compatibility(self):
        self.git("rm", "-r", "services/d-notify/src/main/resources/db/migration")
        self.git("commit", "-m", "missing migration")
        self.record("v4.0.0", 400)
        with self.assertRaisesRegex(self.mod.ReleaseError, "RELEASE_MIGRATIONS_INCOMPLETE"):
            self.mod.build(self.root, "v4.0.0", 400, request=self.request)

    def test_req_p_032_handoff_output_is_exclusive_and_not_a_symlink(self):
        output = self.fixture.fixture.folder / "handoff.json"
        self.mod.write(output, self.build())
        self.assertEqual("v2.0.0", json.loads(output.read_text())["release"]["manifest"]["version"])
        with self.assertRaisesRegex(self.mod.ReleaseError, "RELEASE_HANDOFF_OUTPUT_EXISTS"):
            self.mod.write(output, {})
        link = output.with_name("link.json")
        link.symlink_to(output)
        with self.assertRaises(self.mod.ReleaseError):
            self.mod.write(link, {})
        self.assertIn("release", json.loads(output.read_text()))


if __name__ == "__main__":
    unittest.main()
