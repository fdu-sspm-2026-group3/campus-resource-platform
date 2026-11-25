#!/usr/bin/env python3
"""Explicit test-only OCI export, verification, SSH transport and local image-ID import."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from cloud_config import Failure, image_checked, outside_checkout, secret_file
from cloud_oci import docker_archive, loaded_checked, verify
from cloud_registry import export

KEYS = {"POSTGRES_IMAGE", "MAVEN_IMAGE", "JRE_IMAGE", "NODE_IMAGE", "NGINX_IMAGE"}


def test_only():
    if os.getenv("ENV") != "test" or os.getenv("CLOUD_OFFLINE_TEST") != "yes":
        raise Failure("OFFLINE_TEST_ONLY")


def checked_arguments():
    test_only()
    registries = set((os.getenv("CLOUD_TRUSTED_REGISTRIES") or "").split(","))
    if not registries or "" in registries:
        raise Failure("CLOUD_TRUSTED_REGISTRIES_REQUIRED")
    reference = image_checked(os.getenv("CLOUD_PROBE_IMAGE"), registries)
    if not re.fullmatch(r".+@sha256:[a-f0-9]{64}", reference):
        raise Failure("CLOUD_IMAGE_DIGEST_REQUIRED")
    if not os.getenv("CLOUD_OFFLINE_ARCHIVE"):
        raise Failure("OFFLINE_ARCHIVE_REQUIRED")
    archive = outside_checkout(os.environ["CLOUD_OFFLINE_ARCHIVE"])
    if archive.parent.stat().st_mode & 0o077:
        raise Failure("PRIVATE_OFFLINE_DIRECTORY_REQUIRED")
    return reference, archive


def execute(operation):
    reference, archive = checked_arguments()
    if operation not in ("export", "verify", "send", "import"):
        raise Failure("INVALID_OFFLINE_OPERATION")
    with tempfile.TemporaryDirectory(prefix=".csp-oci-", dir=archive.parent) as temporary:
        folder = Path(temporary)
        if operation == "export":
            if archive.exists():
                raise Failure("OFFLINE_ARCHIVE_ALREADY_EXISTS")
            checksum = export(reference, archive, folder / "layout")
            verify(archive, checksum, reference, folder / "verified")
            archive.chmod(0o600)
            print("OFFLINE_OCI_EXPORTED archiveSha256=" + checksum + " reference=" + reference)
            return
        checksum = os.getenv("CLOUD_OFFLINE_SHA256")
        proof = verify(archive, checksum, reference, folder / "verified")
        if operation == "send":
            target = os.getenv("CLOUD_OFFLINE_SSH_TARGET") or ""
            remote = os.getenv("CLOUD_OFFLINE_REMOTE_ARCHIVE") or ""
            if (not re.fullmatch(r"(?:[a-zA-Z0-9_.-]+@)?[a-zA-Z0-9_.-]+", target)
                    or not re.fullmatch(r"/[a-zA-Z0-9_./-]+", remote) or ".." in Path(remote).parts):
                raise Failure("UNSAFE_OFFLINE_SSH_ARGUMENT")
            # Exclusive create prevents overwriting a prior archive; shell operands are allowlisted.
            command = "umask 077; set -C; cat > " + remote
            with archive.open("rb") as source:
                subprocess.run(["ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
                                target, command], stdin=source, check=True, timeout=1800)
            response = subprocess.check_output(["ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
                                                target, "sha256sum " + remote], text=True, timeout=30)
            if response.split()[0] != checksum:
                raise Failure("OFFLINE_REMOTE_ARCHIVE_HASH_MISMATCH")
            print("OFFLINE_OCI_SENT archiveSha256=" + checksum)
            return
        if operation == "import":
            key = os.getenv("CLOUD_OFFLINE_IMAGE_KEY")
            if key not in KEYS or not os.getenv("CLOUD_OFFLINE_ENV_FILE"):
                raise Failure("OFFLINE_BASE_IMAGE_KEY_REQUIRED")
            output = outside_checkout(os.environ["CLOUD_OFFLINE_ENV_FILE"])
            if output.parent.stat().st_mode & 0o077 or "test" not in output.parts:
                raise Failure("PRIVATE_TEST_OFFLINE_FILE_REQUIRED")
            if output.exists():
                secret_file(output)
            docker = docker_archive(proof, folder / "docker.tar")
            subprocess.run(["docker", "load", "--input", str(docker)], check=True,
                           capture_output=True, timeout=600)
            image = json.loads(subprocess.check_output(["docker", "image", "inspect", proof["localTag"]],
                                                        timeout=30))[0]
            saved = folder / "loaded.tar"
            subprocess.run(["docker", "image", "save", "-o", str(saved), image["Id"]],
                           check=True, capture_output=True, timeout=600)
            actual_id = loaded_checked(proof, image, saved)
            values = {}
            if output.exists():
                for line in output.read_text().splitlines():
                    name, separator, value = line.partition("=")
                    if not separator or name not in KEYS or not re.fullmatch(r"sha256:[a-f0-9]{64}", value):
                        raise Failure("INVALID_OFFLINE_IMAGE_FILE")
                    values[name] = value
            values[key] = actual_id
            receipt = output.with_name(output.name + "." + key + ".proof.json")
            if receipt.exists() or receipt.is_symlink():
                secret_file(receipt)
            layout_name = "." + key + "-" + proof["imageId"].split(":")[1]
            layout = outside_checkout(output.parent / layout_name)
            if layout.exists():
                if not layout.is_dir() or layout.stat().st_mode & 0o077:
                    raise Failure("UNSAFE_OFFLINE_LAYOUT")
                raw = layout / "blobs/sha256" / reference.split("@sha256:")[1]
                from cloud_oci import file_digest
                if not raw.is_file() or "sha256:" + file_digest(raw) != reference.split("@")[1]:
                    raise Failure("OFFLINE_LAYOUT_HASH_MISMATCH")
            else:
                # Retain original compressed blobs for BuildKit's verified OCI context.
                shutil.copytree(folder / "verified", layout)
                os.chmod(layout, 0o700)
            descriptor, temporary_path = tempfile.mkstemp(prefix=".offline-", dir=output.parent)
            try:
                with os.fdopen(descriptor, "w") as stream:
                    stream.write("".join(name + "=" + value + "\n" for name, value in sorted(values.items())))
                    stream.flush()
                    os.fsync(stream.fileno())
                os.replace(temporary_path, output)
                receipt.write_text(json.dumps({name: proof[name] for name in
                                  ("reference", "platform", "imageId", "archiveSha256")} | {
                                      "loadedImageId": actual_id, "layoutDirectory": layout_name}, indent=2) + "\n")
                receipt.chmod(0o600)
            finally:
                Path(temporary_path).unlink(missing_ok=True)
        print("OFFLINE_OCI_VERIFIED platform=linux/amd64 configDigest=" + proof["imageId"]
              + (" loadedImageId=" + actual_id if operation == "import" else "")
              + " archiveSha256=" + checksum + " registryProof=original-manifest")


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2:
            raise Failure("INVALID_OFFLINE_OPERATION")
        execute(sys.argv[1])
    except (Failure, OSError, ValueError, KeyError, subprocess.SubprocessError) as failure:
        print(str(failure) if isinstance(failure, Failure) else "OFFLINE_OPERATION_FAILED", file=sys.stderr)
        sys.exit(1)
