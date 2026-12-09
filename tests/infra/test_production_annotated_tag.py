"""REQ-P-032：真实远端带注释标签必须保留原对象，不用强制fetch修补。"""
import importlib
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))


class AnnotatedTagTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("release_manifest")
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        folder = Path(self.temp.name)
        self.remote, self.root = folder / "remote.git", folder / "checkout"
        self.root.mkdir()
        self.git("init", "-b", "main")
        self.git("config", "user.name", "Release Fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        (self.root / "source").write_text("tagged source")
        self.git("add", "source")
        self.git("commit", "-m", "source")
        self.git("tag", "-a", "v1.2.3", "-m", "release")
        self.commit = self.git("rev-parse", "HEAD")
        self.tag = self.git("rev-parse", "refs/tags/v1.2.3")
        subprocess.run(["git", "clone", "--bare", str(self.root), str(self.remote)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.git("remote", "add", "origin", self.mod.SOURCE_URL + ".git")
        self.git("checkout", "--detach", self.commit)
        original_git = self.mod.git

        def local_transport(root, *arguments):
            # 仅将真实fetch传输转向本地远端，避免get-url也被重写而触发来源拒绝。
            if arguments[0] == "fetch":
                redirect = "url." + str(self.remote) + ".insteadOf=" + self.mod.SOURCE_URL + ".git"
                return original_git(root, "-c", redirect, *arguments)
            return original_git(root, *arguments)

        transport = patch.object(self.mod, "git", side_effect=local_transport)
        transport.start()
        self.addCleanup(transport.stop)

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root,
                                       text=True, stderr=subprocess.DEVNULL).strip()

    def test_req_p_032_commit_checkout_preserves_annotated_tag_and_refresh_succeeds(self):
        self.mod.refresh(self.root, "v1.2.3")
        self.assertNotEqual(self.commit, self.tag)
        self.assertEqual(self.tag, self.git("rev-parse", "refs/tags/v1.2.3"))
        self.assertEqual(self.commit, self.mod.source(self.root, "v1.2.3", checkout=True))

    def test_req_p_032_stripped_or_changed_local_tag_is_rejected_without_force(self):
        self.git("update-ref", "refs/tags/v1.2.3", self.commit)
        with self.assertRaisesRegex(self.mod.ReleaseError, "INVALID_RELEASE_GIT_REF"):
            self.mod.refresh(self.root, "v1.2.3")
        self.assertEqual(self.commit, self.git("rev-parse", "refs/tags/v1.2.3"))


if __name__ == "__main__":
    unittest.main()
