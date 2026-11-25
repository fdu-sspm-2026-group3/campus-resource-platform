"""REQ-P-014: actual archive/file boundaries; no download/register/service."""
import hashlib
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class RunnerArchiveTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.private = Path(self.temporary.name)
        self.private.chmod(0o700)
        self.archive = self.private / "actions-runner-linux-x64-2.338.2.tar.gz"
        self.target = self.private / "runner"
        self.target.mkdir(mode=0o700)
        spec = importlib.util.spec_from_file_location("runner_archive_test", ROOT / "scripts/cloud-runner.py")
        self.runner = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.runner)
        self.make_archive()

    def make_archive(self, architecture=62, escaping=False):
        elf = bytearray(20)
        elf[:5] = b"\x7fELF\x02"
        elf[18:20] = architecture.to_bytes(2, "little")
        with tarfile.open(self.archive, "w:gz") as archive:
            for name, content in (("config.sh", b"fixture"), ("bin/systemd.svc.sh.template", b"fixture"),
                                  ("bin/Runner.Listener", bytes(elf))):
                row = tarfile.TarInfo(name)
                row.size = len(content)
                archive.addfile(row, io.BytesIO(content))
            if escaping:
                link = tarfile.TarInfo("bin/escape")
                link.type = tarfile.SYMTYPE
                link.linkname = "../../outside"
                archive.addfile(link)
        self.archive.chmod(0o600)
        self.checksum = hashlib.sha256(self.archive.read_bytes()).hexdigest()

    def invoke(self, archive=None, checksum=None):
        return self.runner.import_archive(self.target, str(archive or self.archive),
                                          "2.338.2", checksum or self.checksum)

    def test_req_p_014_exact_archive_installs_atomically_without_network_or_registration(self):
        before = self.archive.read_bytes()
        self.invoke()
        self.assertEqual(before, self.archive.read_bytes())
        self.assertEqual(0o700, self.target.stat().st_mode & 0o777)
        self.assertEqual(b"fixture", (self.target / "config.sh").read_bytes())
        self.assertFalse((self.target / ".runner").exists())
        self.assertFalse((self.target / ".credentials").exists())
        self.assertEqual({"config.sh", "bin"}, {path.name for path in self.target.iterdir()})

    def test_req_p_014_bad_sha_and_elf_keep_empty_target_and_archive(self):
        inode = self.target.stat().st_ino
        with self.assertRaisesRegex(Exception, "RUNNER_CHECKSUM_MISMATCH"):
            self.invoke(checksum="f" * 64)
        self.assertEqual(inode, self.target.stat().st_ino)
        self.assertEqual([], list(self.target.iterdir()))
        self.make_archive(architecture=183)
        with self.assertRaisesRegex(Exception, "RUNNER_AMD64_BINARY_REQUIRED"):
            self.invoke()
        self.assertEqual(inode, self.target.stat().st_ino)
        self.assertEqual([], list(self.target.iterdir()))
        self.assertTrue(self.archive.is_file())

    def test_req_p_014_nonempty_target_unsafe_tar_and_archive_links_are_rejected(self):
        (self.target / "existing").write_text("keep")
        with self.assertRaises(Exception):
            self.invoke()
        self.assertEqual("keep", (self.target / "existing").read_text())
        (self.target / "existing").unlink()
        self.make_archive(escaping=True)
        with self.assertRaisesRegex(Exception, "UNSAFE_RUNNER_ARCHIVE"):
            self.invoke()
        self.assertFalse((self.private / "outside").exists())
        self.make_archive()
        hardlink = self.private / "copy.tar.gz"
        os.link(self.archive, hardlink)
        with self.assertRaises(Exception):
            self.invoke()
        hardlink.unlink()
        link = self.private / "link.tar.gz"
        link.symlink_to(self.archive)
        with self.assertRaises(Exception):
            self.invoke(archive=link)
        self.assertEqual([], list(self.target.iterdir()))

    def test_req_p_014_private_path_filename_mode_and_version_are_required(self):
        self.archive.chmod(0o644)
        with self.assertRaises(Exception):
            self.invoke()
        self.archive.chmod(0o600)
        wrong = self.private / "wrong.tar.gz"
        self.archive.rename(wrong)
        with self.assertRaises(Exception):
            self.invoke(archive=wrong)
        wrong.rename(self.archive)
        self.target.chmod(0o755)
        with self.assertRaises(Exception):
            self.invoke()
        self.target.chmod(0o700)
        with self.assertRaises(Exception):
            self.runner.import_archive(self.target, str(self.archive), "invalid", self.checksum)

    def test_req_p_014_make_import_rejects_host_or_missing_archive_without_download(self):
        result = subprocess.run(["make", "-f", "Makefile", "-f", "scripts/cloud-tools.mk",
                                 "cloud-runner-import", "PYTHON=" + sys.executable],
                                cwd=ROOT, env=dict(os.environ, CLOUD_RUNNER_DIR=str(self.target),
                                                  CLOUD_RUNNER_VERSION="2.338.2",
                                                  CLOUD_RUNNER_SHA256=self.checksum,
                                                  CLOUD_RUNNER_ARCHIVE=""),
                                capture_output=True, text=True, timeout=10)
        self.assertNotEqual(0, result.returncode)
        self.assertTrue("RUNNER_ARCHIVE_REQUIRED" in result.stderr or
                        "LINUX_AMD64_RUNNER_REQUIRED" in result.stderr, result.stderr)
        self.assertEqual([], list(self.target.iterdir()))
        self.assertNotIn("RUNNER_DOWNLOAD", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
