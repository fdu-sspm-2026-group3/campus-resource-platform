"""REQ-P-014: source attribution, official byte equality and private cache archive."""
import hashlib
import importlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class MavenCacheTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.private = Path(self.temporary.name) / "test"
        self.private.mkdir(mode=0o700)
        self.repo = self.private / "repository"
        self.coordinate = "org/csp/fixture/1/fixture-1.jar"
        path = self.repo / self.coordinate
        path.parent.mkdir(parents=True)
        path.write_bytes(b"official.fixture")
        (path.parent / "_remote.repositories").write_text(
            "fixture-1.jar>central=\nlocal-1.jar>=\n")
        (path.parent / "local-1.jar").write_bytes(b"exclude.local")
        (path.parent / "settings.xml").write_text("exclude.private")
        self.archive = self.private / "cache.tar"
        self.sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        self.child = dict(os.environ, CLOUD="1", ENV="test", CLOUD_CACHE_CANDIDATE=self.sha,
                          CLOUD_CACHE_REPOSITORY=str(self.repo), CLOUD_CACHE_ARCHIVE=str(self.archive))

    def module(self):
        return importlib.import_module("cloud-maven-cache")

    def exported(self):
        module = self.module()
        with patch.dict(os.environ, self.child), \
                patch.object(module, "official_digest", return_value=hashlib.sha256(b"official.fixture").hexdigest()):
            module.export_cache()
        return module

    def test_req_p_014_only_central_byte_verified_files_and_sanitized_markers_enter_archive(self):
        module = self.exported()
        with tarfile.open(self.archive) as archive:
            names = archive.getnames()
            self.assertIn("repository/" + self.coordinate, names)
            self.assertNotIn("settings.xml", json.dumps(names))
            self.assertNotIn("local-1.jar", json.dumps(names))
            manifest = json.load(archive.extractfile("manifest.json"))
        self.assertEqual(self.sha, manifest["candidate"])
        self.assertEqual(module.CENTRAL, manifest["source"])
        self.assertEqual(0o600, self.archive.stat().st_mode & 0o777)
        digest = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        result = module.verify_cache(self.archive, digest, self.sha, self.private / "verified")
        self.assertEqual(1, result["artifactCount"])

    def test_req_p_014_mismatched_official_bytes_fail_without_archive_or_local_changes(self):
        module = self.module()
        before = (self.repo / self.coordinate).read_bytes()
        with patch.dict(os.environ, self.child), patch.object(module, "official_digest", return_value="f" * 64):
            with self.assertRaisesRegex(Exception, "MAVEN_CACHE_OFFICIAL_MISMATCH"):
                module.export_cache()
        self.assertFalse(self.archive.exists())
        self.assertEqual(before, (self.repo / self.coordinate).read_bytes())

    def test_req_p_014_sha_candidate_extra_members_and_hash_tampering_are_rejected(self):
        module = self.exported()
        digest = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        for checksum, candidate in (("f" * 64, self.sha), (digest, "f" * 40)):
            with self.assertRaises(Exception):
                module.verify_cache(self.archive, checksum, candidate, self.private / "invalid")
        with tarfile.open(self.archive) as archive:
            rows = {member.name: archive.extractfile(member).read() for member in archive}
        for name, value in (("../../escape", b"unsafe"),
                            ("repository/" + self.coordinate, b"tampered")):
            bad = self.private / ("bad-" + hashlib.sha256(name.encode()).hexdigest()[:8] + ".tar")
            data = rows | {name: value}
            with tarfile.open(bad, "w") as archive:
                for filename, contents in data.items():
                    member = tarfile.TarInfo(filename)
                    member.size = len(contents)
                    archive.addfile(member, io.BytesIO(contents))
            bad.chmod(0o600)
            with self.assertRaises(Exception):
                module.verify_cache(bad, hashlib.sha256(bad.read_bytes()).hexdigest(),
                                    self.sha, self.private / "invalid")

    def test_req_p_014_make_prod_rejected_before_network_and_policy_scope_matches(self):
        module = self.module()
        result = subprocess.run(["make", "-f", "Makefile", "-f", "scripts/cloud-tools.mk",
                                 "cloud-maven-cache-export", "ENV=prod", "PYTHON=" + sys.executable],
                                cwd=ROOT, env=self.child, capture_output=True, text=True, timeout=5)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("MAVEN_CACHE_TEST_ONLY", result.stderr)
        from cloud_maven import policy
        clean = {key: value for key, value in self.child.items() if not key.startswith("CLOUD_MAVEN_")}
        with patch.dict(os.environ, clean, clear=True):
            self.assertEqual(policy("test")["args"]["CSP_MAVEN_CACHE_SCOPE"], module.cache_scope())
        with patch.dict(os.environ, clean | {"CLOUD_MAVEN_MIRROR_URL": "https://unknown.example"}):
            with self.assertRaises(Exception):
                module.cache_scope()

    def test_req_p_014_seed_dockerfile_uses_oci_cache_secret_and_offline_candidate_check(self):
        module = self.exported()
        text = module.seed_dockerfile(module.cache_scope())
        self.assertIn("FROM csp-cache-maven", text)
        self.assertIn("sharing=locked", text)
        self.assertIn("--network=none", text)
        self.assertIn("maven-build.sh package", text)
        self.assertIn("COPY source/", text)
        self.assertNotIn("go-offline", text)
        self.assertIn("csp_cache_bundle", text)
        self.assertNotIn("apt-get", text)
        self.assertNotIn("|| true", text)

    def test_req_p_014_large_public_cache_uses_readonly_bind_instead_of_small_secret(self):
        module = self.module()
        text = module.seed_dockerfile(module.cache_scope())
        self.assertIn("type=bind,from=csp-cache-bundle", text)
        self.assertIn("readonly", text)
        self.assertNotIn("type=secret", text)
        self.assertNotIn("COPY repository", text)

    def test_req_p_014_replay_does_not_ignore_or_reset_the_warmed_cache_mount(self):
        module = self.module()
        text = module.seed_dockerfile(module.cache_scope())
        self.assertIn("ARG CSP_CACHE_REPLAY", text)
        self.assertIn('test -n "$CSP_CACHE_REPLAY"', text)
        source = (ROOT / "scripts/cloud-maven-cache.py").read_text()
        self.assertNotIn("--no-cache-filter", source)
        self.assertNotIn('"--no-cache"', source)

    def test_req_p_014_package_uses_exact_candidate_source_and_shell_failure_is_not_hidden(self):
        module = self.module()
        output = self.private / "source"
        output.mkdir()
        module.source_files(self.sha, output)
        expected = subprocess.check_output(["git", "show", self.sha +
            ":services/d-identity/src/main/resources/application.yml"], cwd=ROOT)
        self.assertEqual(expected, (output / "services/d-identity/src/main/resources/application.yml").read_bytes())
        self.assertFalse(list(output.rglob("target")))
        binary = self.private / "bin"
        binary.mkdir()
        mvn = binary / "mvn"
        mvn.write_text("#!/bin/sh\nexit 17\n")
        mvn.chmod(0o700)
        timeout = binary / "timeout"
        timeout.write_text("#!/bin/sh\nshift; shift; shift; exec \"$@\"\n")
        timeout.chmod(0o700)
        result = subprocess.run(["bash", str(ROOT / "infra/docker/maven-build.sh"), "package"],
                                env=dict(os.environ, PATH=str(binary) + ":" + os.environ["PATH"]),
                                capture_output=True, text=True, timeout=5)
        self.assertEqual(17, result.returncode)
        self.assertNotIn("status=completed", result.stdout)


if __name__ == "__main__":
    unittest.main()
