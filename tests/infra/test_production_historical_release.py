"""在真实 Git 和私有回执上验证 REQ-P-015／016／032。"""
import copy
import importlib.util
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

import test_production_codearts_pipeline as fixtures
from release_manifest import ReleaseError
from release_history import PINS, resolve


class HistoricalReleaseTest(unittest.TestCase):
    def setUp(self):
        fixtures.PipelineTest.setUp(self)
        self.resolve = resolve
        self.version = "v2.0.0"
        self.manifest = self.fixture.manifests[self.version]
        self.run = "verified-fixture"
        handoff = self.fixture.build()
        self.receipt = {"schemaVersion": 1, "runId": self.run, "status": "VERIFIED",
                        "intent": ["release", self.version, 200], "handoff": handoff,
                        "handoffDigest": self.mod.digest(handoff)}
        self.path = self.state / (self.run + ".json")
        self.private = patch("release_history.STATE", self.state)
        self.private.start()
        self.addCleanup(self.private.stop)
        policy = patch.dict(PINS, {self.version: (
            self.manifest["commit"], 200, self.run, self.receipt["handoffDigest"],
            handoff["release"]["manifestSha256"])}, clear=True)
        policy.start()
        self.addCleanup(policy.stop)
        self.save(self.receipt)

    runtime = fixtures.PipelineTest.runtime
    apply = fixtures.PipelineTest.apply

    def save(self, data):
        self.path.write_text(json.dumps(data))
        self.path.chmod(0o600)

    def test_req_p_032_known_receipt_resolves_without_contacting_missing_actions_run(self):
        def unavailable(*args, **kwargs):
            raise AssertionError("已锁定历史回执应独立于失联归档")
        self.assertEqual(self.manifest, self.resolve(self.root, self.version, 200, unavailable))
        self.assertEqual(self.manifest, self.resolve(self.root, self.version, request=unavailable))

    def test_req_p_032_other_versions_and_normal_entry_still_require_ci(self):
        self.fixture.next_version()
        self.fixture.calls.clear()
        self.assertEqual(self.fixture.manifests["v2.0.1"],
                         self.resolve(self.root, "v2.0.1", 201, self.api))
        self.assertTrue(any("/zip" in path for path in self.fixture.calls))
        self.fixture.archives[200] = b"missing"
        from release_artifact import trusted
        with self.assertRaises(ReleaseError):
            trusted(self.root, self.version, 200, self.api)

    def test_req_p_032_history_rejects_wrong_ci_status_files_and_self_rehashed_receipts(self):
        with self.assertRaisesRegex(ReleaseError, "HISTORICAL_RELEASE_RUN_MISMATCH"):
            self.resolve(self.root, self.version, 201)
        for edit in ("status", "intent", "runId", "handoff", "migrations"):
            with self.subTest(edit=edit):
                data = copy.deepcopy(self.receipt)
                if edit == "status":
                    data["status"] = "PREFLIGHT"
                elif edit == "intent":
                    data["intent"][2] = 201
                elif edit == "runId":
                    data["runId"] = "different"
                else:
                    release = data["handoff"]["release"]
                    if edit == "handoff":
                        release["manifest"]["images"]["web"] = release["manifest"]["images"]["web"][:-64] + "f"*64
                        release["manifestSha256"] = self.mod.digest(release["manifest"])
                    else:
                        release["migrations"] = {}
                    data["handoffDigest"] = self.mod.digest(data["handoff"])
                self.save(data)
                with self.assertRaisesRegex(ReleaseError, "HISTORICAL_RELEASE_RECEIPT_INVALID"):
                    self.resolve(self.root, self.version, 200)
        self.path.unlink()
        with self.assertRaisesRegex(ReleaseError, "HISTORICAL_RELEASE_RECEIPT_INVALID"):
            self.resolve(self.root, self.version, 200)
        self.save(self.receipt)
        self.path.chmod(0o644)
        with self.assertRaisesRegex(ReleaseError, "HISTORICAL_RELEASE_RECEIPT_INVALID"):
            self.resolve(self.root, self.version, 200)
        self.path.rename(self.state / "real")
        self.path.symlink_to(self.state / "real")
        with self.assertRaisesRegex(ReleaseError, "HISTORICAL_RELEASE_RECEIPT_INVALID"):
            self.resolve(self.root, self.version, 200)

    def test_req_p_032_same_version_name_cannot_replace_tag_commit(self):
        self.fixture.next_version()
        self.fixture.git("tag", "-f", self.version)
        with self.assertRaisesRegex(ReleaseError, "HISTORICAL_RELEASE_RECEIPT_INVALID"):
            self.resolve(self.root, self.version, 200)

    def test_req_p_015_history_still_requires_current_preflight_and_rechecks_before_apply(self):
        def unused(*args, **kwargs):
            raise AssertionError("历史版本应从回执重新验证")
        args = dict(root=self.root, state=self.state, request=unused, runtime=self.runtime, resolver=self.resolve)
        with self.assertRaisesRegex(ReleaseError, "CODEARTS_RUN_RECORD_REQUIRED"):
            self.mod.apply("new-approval", deploy=self.apply, **args)
        first = self.mod.preflight("new-approval", "release", self.version, 200, **args)
        self.assertEqual("PREFLIGHT", first["status"])
        self.path.unlink()
        with self.assertRaisesRegex(ReleaseError, "HISTORICAL_RELEASE_RECEIPT_INVALID"):
            self.mod.apply("new-approval", deploy=self.apply, **args)
        self.assertEqual([], self.applied)

    def test_req_p_032_cloud_dispatch_requires_current_applying_receipt_and_pinned_digest(self):
        from release_history import approved
        digest = self.receipt["handoff"]["release"]["manifestSha256"]
        checking = dict(root=self.root, version=self.version, run_id=200, request=self.api,
                        reviewed=digest, operation="up", pipeline_run="next-run")
        with self.assertRaises(ReleaseError):
            approved(**checking)
        record = self.mod.preflight("next-run", "release", self.version, 200, root=self.root,
                                    state=self.state, request=self.api, runtime=self.runtime,
                                    resolver=self.resolve)
        with self.assertRaisesRegex(ReleaseError, "CODEARTS_APPROVED_RELEASE_MISMATCH"):
            approved(**checking)
        record["status"] = "APPLYING"
        self.mod.save(self.state, "next-run", record)
        self.assertEqual(self.manifest, approved(**checking))
        for override in ({"operation": "rollback"}, {"reviewed": None}, {"run_id": 201},
                         {"reviewed": "sha256:" + "b"*64}):
            with self.subTest(override=override), self.assertRaises(ReleaseError):
                approved(**(checking | override))
        self.path.unlink()
        with self.assertRaisesRegex(ReleaseError, "HISTORICAL_RELEASE_RECEIPT_INVALID"):
            approved(**checking)

    def test_req_p_016_history_supports_native_upgrade_and_rollback_with_unchanged_rows(self):
        self.fixture.next_version()
        newer = "v2.0.1"
        from release_handoff import build
        b = build(self.root, newer, 201, self.version, 200, self.api)
        b_run, b_hash = "verified-b", self.mod.digest(b)
        b_manifest = b["release"]["manifest"]
        self.mod.save(self.state, b_run, {"schemaVersion": 1, "runId": b_run,
                      "intent": ["release", newer, 201], "status": "VERIFIED",
                      "handoff": b, "handoffDigest": b_hash})
        volume, rows = "fixture-volume", {"db_m3_prod": {"ticket": ["1"]}}
        self.running = self.mod.runtime_record(self.manifest, volume, rows)

        def unavailable(*args, **kwargs):
            raise AssertionError("GitHub 原 CI 已不可读")

        def execute(command, run):
            from codearts_ssh import parse
            from release_history import approved
            action, version, ci, digest = parse(command)
            manifest = approved(self.root, version, ci, unavailable, reviewed=digest,
                                operation="up" if action == "release" else "rollback", pipeline_run=run)
            self.running = self.mod.runtime_record(manifest, volume, rows)

        with patch.dict(PINS, {newer: (b_manifest["commit"], 201, b_run, b_hash,
                                      b["release"]["manifestSha256"])}):
            args = dict(root=self.root, state=self.state, request=unavailable, runtime=self.runtime,
                        resolver=resolve)
            for run, operation, version, ci in (
                    ("upgrade", "release", newer, 201), ("back-to-a", "rollback", self.version, 200)):
                pre = self.mod.preflight(run, operation, version, ci, **args)
                self.assertEqual("PREFLIGHT", pre["status"])
                self.mod.apply(run, deploy=lambda command: execute(command, run), **args)
                self.assertEqual(version, self.running["version"])
                self.assertEqual(rows, self.running["databaseIds"])
                self.assertEqual("VERIFIED", self.mod.verify(
                    run, state=self.state, runtime=self.runtime)["status"])
                self.assertEqual("VERIFIED", self.mod.apply(
                    run, deploy=lambda command: self.fail("核验完成后不应再次部署"), **args)["status"])

    def test_req_p_032_cloud_adapter_does_not_take_history_from_an_unbound_context(self):
        import production
        from cloud_config import release_context
        from release_history import CONTEXT

        script = Path(production.__file__).with_name("cloud-production.py")
        spec = importlib.util.spec_from_file_location("cloud_production_fixture", script)
        adapter = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(adapter)
        digest = self.receipt["handoff"]["release"]["manifestSha256"]
        with patch.dict(os.environ, {CONTEXT: "no-such-run", "RELEASE_MANIFEST_SHA256": digest}, clear=True):
            context = {}
            release_context(context)
        for mode, context in (("cloud", context), ("github", context | {"GITHUB_ACTIONS": "true"}),
                              ("standalone", {})):
            with self.subTest(mode=mode), patch.dict(os.environ, context, clear=True), \
                    patch.object(production, "render"), patch.object(production, "execute") as entry:
                adapter.execute("up")
                self.assertEqual(("up",), entry.call_args.args)
                if mode == "cloud":
                    resolver = entry.call_args.kwargs["resolver"]
                    with self.assertRaisesRegex(ReleaseError, "CODEARTS_APPROVED_RELEASE_MISMATCH"):
                        resolver(self.root, self.version, 200, self.api)
                else:
                    self.assertEqual({}, entry.call_args.kwargs)
