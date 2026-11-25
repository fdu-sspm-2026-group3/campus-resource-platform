"""REQ-P-014: bounded HTTPS downloads fail closed without installing anything."""
import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class CloudBootstrapTest(unittest.TestCase):
    def test_req_p_014_runner_archive_allows_internal_symlink_but_rejects_escape(self):
        import io
        import tarfile
        script = ROOT / "scripts/cloud-runner.py"
        spec = importlib.util.spec_from_file_location("cloud_runner_link", script)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            archive = directory / "runner.tar.gz"
            with tarfile.open(archive, "w:gz") as bundle:
                row = tarfile.TarInfo("lib/npm.js")
                row.size = 7
                bundle.addfile(row, io.BytesIO(b"fixture"))
                link = tarfile.TarInfo("bin/npm")
                link.type = tarfile.SYMTYPE
                link.linkname = "../lib/npm.js"
                bundle.addfile(link)
            target = directory / "good"
            target.mkdir()
            module.unpack(archive, target)
            self.assertEqual(b"fixture", (target / "bin/npm").read_bytes())
            with tarfile.open(archive, "w:gz") as bundle:
                link = tarfile.TarInfo("bin/npm")
                link.type = tarfile.SYMTYPE
                link.linkname = "../../escape"
                bundle.addfile(link)
            target = directory / "bad"
            target.mkdir()
            with self.assertRaises(Exception):
                module.unpack(archive, target)

    def test_req_p_014_official_runner_asset_fits_bounded_download_budget(self):
        script = ROOT / "scripts/cloud-runner.py"
        spec = importlib.util.spec_from_file_location("cloud_runner_size", script)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        self.assertGreaterEqual(getattr(module, "MAX_RUNNER_DOWNLOAD", 0), 228071396)
        self.assertLessEqual(getattr(module, "MAX_RUNNER_DOWNLOAD", 0), 536870912)

    def test_req_p_014_runner_probe_does_not_require_linux_or_register(self):
        script = ROOT / "scripts/cloud-runner.py"
        spec = importlib.util.spec_from_file_location("cloud_runner_probe", script)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        self.assertTrue(callable(getattr(module, "probe", None)), "prepare-only runner probe missing")

    def test_req_p_014_bootstrap_has_signed_source_and_real_compose_probe(self):
        script = ROOT / "scripts/cloud-bootstrap.sh"
        self.assertTrue(script.is_file(), "bootstrap implementation missing")
        self.assertEqual(0, subprocess.run(["bash", "-n", str(script)]).returncode)
        text = script.read_text()
        for required in ("signed-by=", "9DC858229FC7DD38854AE2D88D81803C0EBFCD88",
                         "repo.huaweicloud.com/docker-ce", "--fail", "--max-time", "!reset", "!override"):
            self.assertIn(required, text)
        self.assertNotIn("curl |", text)
        self.assertNotIn("usermod", text)

    def test_req_p_014_untrusted_install_source_is_rejected_before_sudo(self):
        script = ROOT / "scripts/cloud-bootstrap.sh"
        self.assertTrue(script.is_file(), "bootstrap implementation missing")
        result = subprocess.run(["bash", str(script)], env=dict(os.environ, CLOUD_APT_SOURCE="untrusted"),
                                capture_output=True, text=True, timeout=5)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UNTRUSTED_DOCKER_APT_SOURCE", result.stderr)

    def test_req_p_014_runner_requires_digest_and_https_before_download(self):
        script = ROOT / "scripts/cloud-runner.py"
        self.assertTrue(script.is_file(), "runner implementation missing")
        spec = importlib.util.spec_from_file_location("cloud_runner", script)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with self.assertRaisesRegex(Exception, "RUNNER_CHECKSUM_REQUIRED"):
            module.release_checked("2.321.0", "")
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "runner.tar.gz"
            with self.assertRaisesRegex(Exception, "UNTRUSTED_RUNNER_DOWNLOAD"):
                module.download("http://example.org/runner", "a" * 64, path)
            self.assertFalse(path.exists())


if __name__ == "__main__":
    unittest.main()
