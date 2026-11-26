"""REQ-P-014: immutable references, actual inspect metadata and failed pull propagation."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
REFERENCE = "registry.example/csp/postgres@sha256:" + "a" * 64


def module():
    path = ROOT / "scripts/cloud-images.py"
    if not path.is_file():
        raise AssertionError("cloud image probe implementation missing")
    spec = importlib.util.spec_from_file_location("cloud_images", path)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


class CloudImagesTest(unittest.TestCase):
    def test_req_p_014_probe_requires_allowlisted_full_digest(self):
        mod = module()
        self.assertEqual(REFERENCE, mod.reference_checked(REFERENCE, {"registry.example"}))
        for value in ("registry.example/csp/postgres:16", "unknown.example/csp/pg@sha256:" + "a" * 64,
                      "registry.example/csp/pg@sha256:a", "postgres:16-alpine"):
            with self.subTest(value=value), self.assertRaises(Exception):
                mod.reference_checked(value, {"registry.example"})

    def test_req_p_014_architecture_and_registry_digest_are_checked(self):
        mod = module()
        inspected = {"Os": "linux", "Architecture": "amd64", "RepoDigests": [REFERENCE],
                     "Id": "sha256:" + "b" * 64}
        self.assertEqual(inspected["Id"], mod.inspected_checked(REFERENCE, [inspected]))
        for override in ({"Architecture": "arm64"}, {"Os": "windows"}, {"RepoDigests": []},
                         {"RepoDigests": ["registry.example/csp/postgres@sha256:" + "c" * 64]}):
            with self.subTest(override=override), self.assertRaises(Exception):
                mod.inspected_checked(REFERENCE, [dict(inspected, **override)])

    def test_req_p_014_pull_failure_stops_before_inspection(self):
        module()
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            docker = directory / "docker"
            docker.write_text("#!/bin/sh\nprintf '%s\\n' \"$*\" >> \"$CALLS\"\nexit 7\n")
            docker.chmod(0o700)
            calls = directory / "calls"
            child = dict(os.environ, PATH=str(directory) + ":" + os.environ["PATH"], CALLS=str(calls),
                         CLOUD_PROBE_IMAGE=REFERENCE, CLOUD_TRUSTED_REGISTRIES="registry.example")
            result = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/cloud-images.py")],
                                    env=child, capture_output=True, text=True, timeout=5)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("CLOUD_IMAGE_PULL_FAILED", result.stderr)
            self.assertEqual(["pull --platform linux/amd64 " + REFERENCE], calls.read_text().splitlines())


if __name__ == "__main__":
    unittest.main()
