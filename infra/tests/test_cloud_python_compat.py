"""REQ-P-014: Python 3.10 cloud paths must hash without hashlib.file_digest."""
import ast
import hashlib
import importlib
import importlib.util
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


def runner():
    spec = importlib.util.spec_from_file_location("cloud_runner_compat", ROOT / "scripts/cloud-runner.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class PythonCompatTest(unittest.TestCase):
    def test_req_p_014_oci_hashes_multichunk_file_without_python311_api(self):
        module = importlib.import_module("cloud_oci")
        data = b"cloud-python310\0" * 200000
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "blob"
            path.write_bytes(data)
            with patch.dict(hashlib.__dict__):
                hashlib.__dict__.pop("file_digest", None)
                self.assertEqual(hashlib.sha256(data).hexdigest(), module.file_digest(path))
                path.write_bytes(b"")
                self.assertEqual(hashlib.sha256(b"").hexdigest(), module.file_digest(path))

    def test_req_p_014_runner_cached_archive_hash_works_without_python311_api(self):
        module = runner()
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            archive = directory / "actions-runner-linux-x64-2.338.2.tar.gz"
            archive.write_bytes(b"fixture-content")
            with patch.dict(os.environ, CLOUD_RUNNER_DIR=str(directory), CLOUD_RUNNER_VERSION="2.338.2",
                            CLOUD_RUNNER_SHA256=hashlib.sha256(b"different").hexdigest()):
                with patch.dict(hashlib.__dict__):
                    hashlib.__dict__.pop("file_digest", None)
                    with self.assertRaisesRegex(module.Failure, "RUNNER_CHECKSUM_MISMATCH"):
                        module.probe()

    def test_req_p_014_cloud_scripts_parse_and_import_on_python310(self):
        for path in sorted((ROOT / "scripts").glob("cloud*.py")):
            with self.subTest(script=path.name):
                tree = ast.parse(path.read_text(), filename=str(path), feature_version=(3, 10))
                for node in ast.walk(tree):
                    if isinstance(node, (ast.Import, ast.ImportFrom)):
                        names = [alias.name for alias in node.names] if isinstance(node, ast.Import) else [node.module]
                        self.assertNotIn("tomllib", names)
                    if isinstance(node, ast.Call):
                        self.assertFalse(isinstance(node.func, ast.Attribute) and node.func.attr == "file_digest"
                                         and isinstance(node.func.value, ast.Name) and node.func.value.id == "hashlib",
                                         "Python 3.11 hashlib API in " + path.name)
                        if isinstance(node.func, ast.Attribute) and node.func.attr == "extractall":
                            self.assertFalse(any(keyword.arg == "filter" for keyword in node.keywords),
                                             "Python 3.12 tar filter in " + path.name)
                spec = importlib.util.spec_from_file_location("compat_" + path.stem.replace("-", "_"), path)
                module = importlib.util.module_from_spec(spec)
                spec.loader.exec_module(module)


if __name__ == "__main__":
    unittest.main()
