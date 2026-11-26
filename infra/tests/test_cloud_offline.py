"""REQ-P-014: verify OCI bytes and import a real tiny amd64 image; no cloud mutation."""
import gzip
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

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


def encoded(value):
    return json.dumps(value, separators=(",", ":")).encode()


def descriptor(data, media):
    return {"mediaType": media, "digest": "sha256:" + hashlib.sha256(data).hexdigest(), "size": len(data)}


class CloudOfflineTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.path = Path(self.folder.name)
        layer = io.BytesIO()
        with tarfile.open(fileobj=layer, mode="w") as bundle:
            row = tarfile.TarInfo("fixture.txt")
            row.size = 7
            bundle.addfile(row, io.BytesIO(b"fixture"))
        self.raw_layer = layer.getvalue()
        self.layer = gzip.compress(self.raw_layer, mtime=0)
        self.config = encoded({"architecture": "amd64", "os": "linux",
                               "rootfs": {"type": "layers", "diff_ids": ["sha256:" + hashlib.sha256(self.raw_layer).hexdigest()]},
                               "config": {"Cmd": ["/fixture-only"]}, "history": [{"created_by": "offline fixture"}]})
        self.manifest = encoded({"schemaVersion": 2,
                                 "mediaType": "application/vnd.oci.image.manifest.v1+json",
                                 "config": descriptor(self.config, "application/vnd.oci.image.config.v1+json"),
                                 "layers": [descriptor(self.layer, "application/vnd.oci.image.layer.v1.tar+gzip")]})
        self.reference = "registry.example/base/fixture@sha256:" + hashlib.sha256(self.manifest).hexdigest()
        self.archive = self.path / "fixture.oci.tar"
        self.members = {
            "oci-layout": encoded({"imageLayoutVersion": "1.0.0"}),
            "source.json": encoded({"reference": self.reference, "platform": "linux/amd64"}),
            "index.json": encoded({"schemaVersion": 2, "manifests": [descriptor(self.manifest,
                                  "application/vnd.oci.image.manifest.v1+json")]}),
        }
        for data in (self.manifest, self.config, self.layer):
            self.members["blobs/sha256/" + hashlib.sha256(data).hexdigest()] = data
        self.write_archive()

    def module(self, name):
        self.assertTrue((ROOT / ("scripts/" + name + ".py")).is_file(), name + " implementation missing")
        return importlib.import_module(name)

    def write_archive(self):
        with tarfile.open(self.archive, "w") as archive:
            for name, data in self.members.items():
                member = tarfile.TarInfo(name)
                member.size = len(data)
                archive.addfile(member, io.BytesIO(data))
        self.checksum = hashlib.sha256(self.archive.read_bytes()).hexdigest()

    def verify(self):
        return self.module("cloud_oci").verify(self.archive, self.checksum, self.reference,
                                               self.path / ("verified-" + self.checksum[:8]))

    def test_req_p_014_raw_manifest_config_layer_and_diff_id_are_preserved(self):
        proof = self.verify()
        self.assertEqual("sha256:" + hashlib.sha256(self.config).hexdigest(), proof["imageId"])
        self.assertEqual(self.reference, proof["reference"])
        self.assertEqual("linux/amd64", proof["platform"])

    def test_req_p_014_archive_manifest_config_and_layer_tampering_are_rejected(self):
        for original in (self.manifest, self.config, self.layer):
            with self.subTest(object=hashlib.sha256(original).hexdigest()):
                name = "blobs/sha256/" + hashlib.sha256(original).hexdigest()
                self.members[name] = original + b"bad"
                self.write_archive()
                with self.assertRaises(Exception):
                    self.verify()
                self.members[name] = original
        self.write_archive()
        with self.assertRaises(Exception):
            self.module("cloud_oci").verify(self.archive, "0" * 64, self.reference, self.path / "invalid")

    def test_req_p_014_unexpected_archive_paths_are_rejected(self):
        self.members["../escape"] = b"bad"
        self.write_archive()
        with self.assertRaises(Exception):
            self.verify()
        self.assertFalse((self.path.parent / "escape").exists())

    def test_req_p_014_wrong_platform_and_diff_ids_are_rejected(self):
        mod = self.module("cloud_oci")
        for config in (encoded({"architecture": "arm64", "os": "linux", "rootfs": {"diff_ids": []}}),
                       encoded({"architecture": "amd64", "os": "linux", "rootfs": {"diff_ids": ["sha256:" + "0" * 64]}})):
            with self.assertRaises(Exception):
                mod.config_checked(json.loads(config), [self.raw_layer])

    def test_req_p_014_real_docker_load_uses_image_id_without_fake_repository_digest(self):
        proof = self.verify()
        archive = self.module("cloud_oci").docker_archive(proof, self.path / "docker.tar")
        result = subprocess.run(["docker", "load", "--input", str(archive)], capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, "real Docker load failed")
        self.addCleanup(subprocess.run, ["docker", "image", "rm", proof["localTag"]],
                        capture_output=True, timeout=30)
        image = json.loads(subprocess.check_output(["docker", "image", "inspect", proof["localTag"]]))[0]
        saved = self.path / "saved.tar"
        subprocess.run(["docker", "image", "save", "-o", str(saved), image["Id"]], check=True, timeout=30)
        image_id = self.module("cloud_oci").loaded_checked(proof, image, saved)
        self.assertEqual("amd64", image["Architecture"])
        self.assertEqual(image_id, image["Id"])
        self.assertNotIn(self.reference, image.get("RepoDigests") or [])
        self.assertTrue(all(value.startswith("csp-offline-base@")
                            for value in image.get("RepoDigests") or []))

    def test_req_p_014_build_uses_verified_oci_context_instead_of_image_id_from(self):
        proof = self.verify()
        import cloud_config
        model = {"services": {"d-identity": {"build": {"args": {"JRE_IMAGE": "sha256:" + "b" * 64}}},
                              "web": {"build": {"args": {}}}}}
        context = {"JRE_IMAGE": "oci-layout://" + str(Path(proof["config"]).parents[2])
                   + "@" + self.reference.split("@")[1]}
        result = cloud_config.build_contexts(model, context)
        self.assertEqual("csp-offline-jre-image", result["services"]["d-identity"]["build"]["args"]["JRE_IMAGE"])
        self.assertEqual(context["JRE_IMAGE"], result["services"]["d-identity"]["build"]
                         ["additional_contexts"]["csp-offline-jre-image"])
        dockerfile = self.path / "Dockerfile"
        dockerfile.write_text("FROM csp-offline-jre-image\nLABEL csp.offline.test=true\n")
        name = "csp-offline-context-test:fixture"
        self.addCleanup(subprocess.run, ["docker", "image", "rm", name], capture_output=True, timeout=30)
        command = ["docker", "build", "--platform", "linux/amd64", "--pull=false", "--build-context",
                   "csp-offline-jre-image=" + context["JRE_IMAGE"], "-t", name, str(self.path)]
        result = subprocess.run(command, capture_output=True, text=True, timeout=60)
        self.assertEqual(0, result.returncode, "verified OCI build context failed")
        image = json.loads(subprocess.check_output(["docker", "image", "inspect", name]))[0]
        self.assertEqual("amd64", image["Architecture"])

    def test_req_p_014_prod_is_rejected_before_network_or_docker(self):
        path = ROOT / "scripts/cloud-offline.py"
        self.assertTrue(path.is_file(), "offline entrypoint missing")
        result = subprocess.run([sys.executable, "-B", str(path), "import"],
                                env=dict(os.environ, ENV="prod", CLOUD_OFFLINE_TEST="yes"),
                                capture_output=True, text=True, timeout=5)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("OFFLINE_TEST_ONLY", result.stderr)


if __name__ == "__main__":
    unittest.main()
