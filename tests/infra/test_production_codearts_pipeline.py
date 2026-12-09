"""REQ-P-015/016：审核前后固定记录、迁移兼容和真实运行证据。"""
import copy
import importlib
import json
import os
from pathlib import Path
import tempfile
import unittest
import test_production_handoff as handoff


class PipelineTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("codearts_pipeline")
        self.fixture = handoff.HandoffTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.root = self.fixture.root
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.state = Path(self.temporary.name).resolve()
        self.state.chmod(0o700)
        self.applied = []
        self.running = None
        self.api = self.fixture.request

    def runtime(self):
        return copy.deepcopy(self.running)

    def apply(self, command):
        self.applied.append(command)
        self.running = self.mod.runtime_record(
            self.fixture.manifests["v2.0.0"], volume="fixture-volume",
            database_ids={"db_m1_prod": {"reservation": ["1", "2"]}})

    def preflight(self, run="run-1", operation="release", version="v2.0.0", ci=200):
        return self.mod.preflight(
            run, operation, version, ci, root=self.root, state=self.state,
            request=self.api, runtime=self.runtime)

    def apply_run(self, run="run-1"):
        return self.mod.apply(
            run, root=self.root, state=self.state, request=self.api,
            runtime=self.runtime, deploy=self.apply)

    def test_req_p_015_cli_accepts_only_typed_fixed_entry_commands(self):
        self.assertEqual(("preflight", "run-1", "release", "v2.0.0", 200),
                         self.mod.parse(["preflight", "run-1", "release", "v2.0.0", "200"]))
        self.assertEqual(("apply", "run-1"), self.mod.parse(["apply", "run-1"]))
        for args in (["apply", "../other"], ["verify", "x", "extra"],
                     ["preflight", "r", "bash", "v2.0.0", "200"],
                     ["preflight", "r", "release", "v2.0.0;id", "200"],
                     ["preflight", "r", "release", "v2.0.0", "0"]):
            with self.subTest(args=args), self.assertRaises(self.mod.ReleaseError):
                self.mod.parse(args)

    def test_req_p_015_preflight_is_read_only_and_reuses_only_identical_intent(self):
        first = self.preflight()
        again = self.preflight()
        self.assertEqual(first["handoff"], again["handoff"])
        self.assertEqual([], self.applied)
        self.assertEqual(0o600, (self.state / "run-1.json").stat().st_mode & 0o777)
        self.fixture.next_version()
        with self.assertRaisesRegex(self.mod.ReleaseError, "CODEARTS_RUN_INTENT_MISMATCH"):
            self.preflight(version="v2.0.1", ci=201)
        self.assertEqual("v2.0.0", first["handoff"]["release"]["manifest"]["version"])

    def test_req_p_015_apply_requires_preflight_and_uses_saved_digest(self):
        with self.assertRaises(self.mod.ReleaseError):
            self.apply_run()
        record = self.preflight()
        result = self.apply_run()
        self.assertEqual("APPLIED", result["status"])
        command = self.applied[0]
        self.assertEqual("release v2.0.0 200 " +
                         record["handoff"]["release"]["manifestSha256"], command)
        self.apply_run()
        self.assertEqual(1, len(self.applied))

    def test_req_p_015_changed_ci_artifact_or_runtime_cannot_apply_reviewed_record(self):
        self.preflight()
        self.fixture.archives[200] = b"changed"
        with self.assertRaises(self.mod.ReleaseError):
            self.apply_run()
        self.assertEqual([], self.applied)
        self.fixture.setUp()
        self.api = self.fixture.request
        self.running = {"unexpected": "deployment"}
        with self.assertRaises(self.mod.ReleaseError):
            self.apply_run()
        self.assertEqual([], self.applied)

    def test_req_p_016_rollback_requires_running_release_and_identical_migrations(self):
        with self.assertRaisesRegex(self.mod.ReleaseError, "CODEARTS_RUNNING_RELEASE_REQUIRED"):
            self.preflight(operation="rollback")
        self.fixture.next_version()
        self.running = self.mod.runtime_record(
            self.fixture.manifests["v2.0.1"], volume="fixture-volume",
            database_ids={"db_m1_prod": {"reservation": ["1", "2"]}})
        result = self.preflight(operation="rollback")
        self.assertEqual("v2.0.1", result["handoff"]["rollback"]["manifest"]["version"])
        self.assertEqual("v2.0.0", result["handoff"]["release"]["manifest"]["version"])
        self.apply_run()
        self.assertEqual("rollback", self.applied[0].split()[0])

    def test_req_p_016_verify_rejects_wrong_images_volume_and_lost_rows(self):
        self.fixture.next_version()
        self.running = self.mod.runtime_record(
            self.fixture.manifests["v2.0.1"], volume="fixture-volume",
            database_ids={"db_m1_prod": {"reservation": ["1", "2"]}})
        self.preflight(operation="rollback")
        self.apply_run()
        self.mod.verify("run-1", state=self.state, runtime=self.runtime)
        baseline = copy.deepcopy(self.running)
        for field in ("images", "volume", "databaseIds"):
            self.running = copy.deepcopy(baseline)
            if field == "images":
                self.running[field]["web"] = "wrong"
            elif field == "volume":
                self.running[field] = "replacement-volume"
            else:
                self.running[field]["db_m1_prod"]["reservation"] = ["1"]
            with self.subTest(field=field), self.assertRaises(self.mod.ReleaseError):
                self.mod.verify("run-1", state=self.state, runtime=self.runtime)

    def test_req_p_015_unsafe_or_tampered_state_cannot_be_used(self):
        self.preflight()
        record = self.state / "run-1.json"
        record.chmod(0o644)
        with self.assertRaises(self.mod.ReleaseError):
            self.apply_run()
        record.chmod(0o600)
        data = json.loads(record.read_text())
        data["handoff"]["release"]["manifestSha256"] = "sha256:" + "0" * 64
        record.write_text(json.dumps(data))
        with self.assertRaises(self.mod.ReleaseError):
            self.apply_run()
        link = self.state / "link.json"
        link.symlink_to(record)
        with self.assertRaises(self.mod.ReleaseError):
            self.mod.verify("link", state=self.state, runtime=self.runtime)


if __name__ == "__main__":
    unittest.main()
