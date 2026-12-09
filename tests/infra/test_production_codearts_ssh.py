"""验证专用 SSH 发布入口拒绝任意命令及不完整发布参数。"""
import importlib
import os
import sys
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))


class CodeArtsSSHTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("codearts_ssh")
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve() / "source"
        self.root.mkdir(mode=0o700)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.capture = self.root / "calls"
        for name in ("git", "make"):
            script = self.bin / name
            script.write_text("#!/usr/bin/env python3\n"
                              "import json,os,sys\n"
                              "with open(" + repr(str(self.capture)) + ", 'a') as f:\n"
                              " f.write(json.dumps({'tool':sys.argv[0].split('/')[-1],'args':sys.argv[1:],"
                              "'digest':os.getenv('RELEASE_MANIFEST_SHA256'),"
                              "'approved':os.getenv('APPROVED'),'cloud':os.getenv('CLOUD')})+'\\n')\n")
            if name == "git":
                script.write_text(script.read_text()
                                  + "if sys.argv[1:]==['remote','get-url','origin']:\n"
                                  + " print('https://github.com/fdu-sspm-2026-group3/campus-resource-platform.git')\n")
            if name == "make":
                script.write_text(script.read_text() + "print('CLOUD_DEPLOYED environment=prod operation=deploy')\n")
            script.chmod(0o700)
        self.key = self.root / "github.json"
        self.key.write_text('{"username":"fixture-reader","token":"fixture-private-token"}')
        self.key.chmod(0o600)
        self.env = patch.dict(os.environ, PATH=str(self.bin) + os.pathsep + os.environ["PATH"],
                              CAPTURE=str(self.capture), GITHUB_TOKEN="untrusted-inherited-token",
                              COMPOSE_FILES="untrusted", ENV="test", VERSION="untrusted")
        self.env.start()
        self.addCleanup(self.env.stop)
        self.digest = "sha256:" + "a" * 64

    def calls(self):
        import json
        return [json.loads(line) for line in self.capture.read_text().splitlines()] if self.capture.exists() else []

    def test_req_p_015_only_release_and_rollback_with_exact_arguments_are_accepted(self):
        for operation in ("release", "rollback"):
            parsed = self.mod.parse(operation + " v1.2.3 123 " + self.digest)
            self.assertEqual((operation, "v1.2.3", 123, self.digest), parsed)
        for command in ("", "bash", "scp -t /tmp/x", "sftp", "release v1.2.3 123",
                        "release v1.2.3 123 " + self.digest + " extra",
                        "release v1.2.3 0 " + self.digest,
                        "release v1.2.3;id 123 " + self.digest,
                        "release v1.2.3 123 $(id)", "release v1.2.3 123 " + self.digest + "\n"):
            with self.subTest(command=command), self.assertRaises(self.mod.ReleaseError):
                self.mod.parse(command)

    def test_req_p_015_missing_or_unsafe_credentials_prevent_source_update(self):
        for path in (self.root / "missing.json", self.key):
            if path == self.key:
                self.key.chmod(0o644)
            with self.assertRaises(self.mod.ReleaseError):
                self.mod.execute("release v1.2.3 123 " + self.digest, self.root, path)
        self.assertEqual([], self.calls())

    def test_req_p_015_release_uses_fixed_production_make_and_no_inherited_override(self):
        self.mod.execute("release v1.2.3 123 " + self.digest, self.root, self.key)
        calls = self.calls()
        self.assertEqual("git", calls[0]["tool"])
        self.assertIn(["fetch", "--no-tags", "origin", "refs/heads/main:refs/remotes/origin/main"],
                      [row["args"] for row in calls])
        self.assertIn(["checkout", "--detach", "refs/remotes/origin/main"], [row["args"] for row in calls])
        self.assertEqual("make", calls[-1]["tool"])
        self.assertIn("cloud-deploy-prod", calls[-1]["args"])
        self.assertIn("ENV=prod", calls[-1]["args"])
        self.assertIn("APPROVED=yes", calls[-1]["args"])
        self.assertNotIn("fixture-private-token", self.capture.read_text())
        self.assertEqual(self.digest, calls[-1]["digest"])
        self.assertEqual("1", calls[-1]["cloud"])

    def test_req_p_016_rollback_uses_same_provenance_gate_and_shared_runtime_lock(self):
        self.mod.execute("rollback v1.2.3 123 " + self.digest, self.root, self.key)
        self.assertIn("cloud-rollback", self.calls()[-1]["args"])
        self.assertFalse(any("docker" in row["tool"] or "-v" in row["args"] for row in self.calls()))

    def test_req_p_015_failed_source_update_cannot_run_make(self):
        script = self.bin / "git"
        script.write_text("#!/bin/sh\nexit 1\n")
        with self.assertRaisesRegex(self.mod.ReleaseError, "CODEARTS_RELEASE_COMMAND_FAILED"):
            self.mod.execute("release v1.2.3 123 " + self.digest, self.root, self.key)
        self.assertEqual([], self.calls())

    def test_req_p_015_symlink_credential_and_source_roots_are_rejected(self):
        link = self.root / "link.json"
        link.symlink_to(self.key)
        with self.assertRaises(self.mod.ReleaseError):
            self.mod.execute("release v1.2.3 123 " + self.digest, self.root, link)
        source_link = self.root / "source-link"
        source_link.symlink_to(self.root)
        with self.assertRaises(self.mod.ReleaseError):
            self.mod.execute("release v1.2.3 123 " + self.digest, source_link, self.key)
        self.assertEqual([], self.calls())

    def test_req_p_015_success_exit_without_runtime_confirmation_is_rejected(self):
        (self.bin / "make").write_text("#!/bin/sh\nexit 0\n")
        with self.assertRaisesRegex(self.mod.ReleaseError, "CODEARTS_RELEASE_RESULT_UNCONFIRMED"):
            self.mod.execute("release v1.2.3 123 " + self.digest, self.root, self.key)

    def test_req_p_015_wrong_origin_and_dirty_source_fail_before_fetch_or_make(self):
        for condition in ("wrong-origin", "dirty"):
            with self.subTest(condition=condition):
                self.capture.unlink(missing_ok=True)
                script = self.bin / "git"
                script.write_text("#!/usr/bin/env python3\nimport sys\n"
                                  "if sys.argv[1:]==['remote','get-url','origin']:\n"
                                  " print(" + repr("https://other.example/unsafe.git" if condition == "wrong-origin"
                                                   else "https://github.com/fdu-sspm-2026-group3/"
                                                   "campus-resource-platform.git") + ")\n"
                                  "elif sys.argv[1] == 'status':\n"
                                  " print(" + repr(" M Makefile" if condition == "dirty" else "") + ")\n")
                with self.assertRaises(self.mod.ReleaseError):
                    self.mod.execute("release v1.2.3 123 " + self.digest, self.root, self.key)
                self.assertEqual([], self.calls())


if __name__ == "__main__":
    unittest.main()
