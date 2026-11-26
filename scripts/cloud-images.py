#!/usr/bin/env python3
"""Pull only an operator-supplied trusted immutable reference; never invent a registry proof."""
import json
import os
import re
import subprocess
import sys
from cloud_config import Failure, image_checked


def reference_checked(reference, registries):
    image_checked(reference, registries)
    if not re.fullmatch(r".+@sha256:[a-f0-9]{64}", reference):
        raise Failure("CLOUD_IMAGE_DIGEST_REQUIRED")
    return reference


def inspected_checked(reference, inspected):
    if not isinstance(inspected, list) or len(inspected) != 1 or not isinstance(inspected[0], dict):
        raise Failure("INVALID_CLOUD_IMAGE_METADATA")
    image = inspected[0]
    if (image.get("Os") != "linux" or image.get("Architecture") != "amd64"
            or reference not in image.get("RepoDigests", [])
            or not re.fullmatch(r"sha256:[a-f0-9]{64}", image.get("Id", ""))):
        raise Failure("CLOUD_IMAGE_PROOF_MISMATCH")
    return image["Id"]


def command(arguments, code, timeout):
    try:
        result = subprocess.run(arguments, capture_output=True, text=True, timeout=timeout)
        if result.returncode:
            raise Failure(code)
        return result.stdout
    except (OSError, subprocess.TimeoutExpired):
        raise Failure(code) from None


def execute():
    registries = set((os.getenv("CLOUD_TRUSTED_REGISTRIES") or "").split(","))
    if not registries or "" in registries:
        raise Failure("CLOUD_TRUSTED_REGISTRIES_REQUIRED")
    reference = reference_checked(os.getenv("CLOUD_PROBE_IMAGE"), registries)
    print("CLOUD_IMAGE_PULLING reference=" + reference, flush=True)
    command(["docker", "pull", "--platform", "linux/amd64", reference], "CLOUD_IMAGE_PULL_FAILED", 600)
    try:
        inspected = json.loads(command(["docker", "image", "inspect", reference],
                                       "CLOUD_IMAGE_INSPECT_FAILED", 30))
        image_id = inspected_checked(reference, inspected)
    except ValueError:
        raise Failure("INVALID_CLOUD_IMAGE_METADATA") from None
    print("CLOUD_IMAGE_READY reference=" + reference + " platform=linux/amd64 imageId=" + image_id)


if __name__ == "__main__":
    try:
        execute()
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        sys.exit(1)
