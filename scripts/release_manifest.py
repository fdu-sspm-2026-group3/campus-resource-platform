"""Immutable release schema and real Git source checks (REQ-P-032)."""
import re
import subprocess

REPOSITORY = "fdu-sspm-2026-group3/campus-resource-platform"
SOURCE_URL = "https://github.com/" + REPOSITORY
REGISTRY = "ghcr.io/" + REPOSITORY
SERVICES = ("d-identity", "d-space", "d-notify", "m1-seat", "m2-room", "m3-ticket", "web")
VERSION = re.compile(r"v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\Z")


class ReleaseError(Exception):
    """Only stable, non-secret diagnostics may reach operator output."""


def git(root, *arguments):
    try:
        result = subprocess.run(["git", *arguments], cwd=root, capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        raise ReleaseError("RELEASE_GIT_UNAVAILABLE") from None
    if result.returncode:
        raise ReleaseError("INVALID_RELEASE_GIT_REF")
    return result.stdout.strip()


def version_checked(version):
    if not isinstance(version, str) or not VERSION.fullmatch(version):
        raise ReleaseError("RELEASE_VERSION_REQUIRED")
    return version


def origin_checked(root):
    if git(root, "remote", "get-url", "origin") not in (
            SOURCE_URL, SOURCE_URL + ".git", "git@github.com:" + REPOSITORY + ".git"):
        raise ReleaseError("WRONG_RELEASE_REPOSITORY")


def clean(root):
    if git(root, "status", "--porcelain", "--untracked-files=all"):
        raise ReleaseError("DIRTY_RELEASE_SOURCE")


def ancestor(root, commit):
    result = subprocess.run(["git", "merge-base", "--is-ancestor", commit, "refs/remotes/origin/main"],
                            cwd=root, capture_output=True, timeout=30)
    return result.returncode == 0


def refresh(root, version):
    version_checked(version)
    origin_checked(root)
    # Never force a changed existing release tag or update the checked-out branch.
    git(root, "fetch", "--no-tags", "origin", "refs/heads/main:refs/remotes/origin/main",
        "refs/tags/" + version + ":refs/tags/" + version)


def source(root, version, checkout=False):
    version_checked(version)
    origin_checked(root)
    commit = git(root, "rev-parse", "--verify", "refs/tags/" + version + "^{commit}")
    if not ancestor(root, commit):
        raise ReleaseError("RELEASE_NOT_FROM_MAIN")
    if checkout:
        clean(root)
        if git(root, "rev-parse", "HEAD") != commit:
            raise ReleaseError("RELEASE_CHECKOUT_MISMATCH")
    return commit


def operator_checked(root):
    origin_checked(root)
    clean(root)
    if not ancestor(root, git(root, "rev-parse", "HEAD")):
        raise ReleaseError("UNTRUSTED_RELEASE_OPERATOR")


def validate(root, data, version, run_id=None):
    commit = source(root, version)
    if (not isinstance(data, dict) or set(data) != {
            "schemaVersion", "repository", "version", "commit", "runId", "images"}
            or type(data.get("schemaVersion")) is not int or data["schemaVersion"] != 1
            or data.get("repository") != REPOSITORY or data.get("version") != version
            or data.get("commit") != commit or type(data.get("runId")) is not int or data["runId"] <= 0
            or run_id is not None and data["runId"] != run_id):
        raise ReleaseError("INVALID_RELEASE_MANIFEST")
    images = data.get("images")
    if not isinstance(images, dict) or set(images) != set(SERVICES):
        raise ReleaseError("INVALID_RELEASE_MANIFEST")
    for service in SERVICES:
        reference = images[service]
        expected = re.escape(REGISTRY + "/" + service + "@sha256:") + r"[0-9a-f]{64}\Z"
        if not isinstance(reference, str) or not re.fullmatch(expected, reference):
            raise ReleaseError("INVALID_RELEASE_MANIFEST")
    return data


def validate_image(manifest, service, inspected):
    labels = (inspected.get("Config") or {}).get("Labels") or {}
    expected = {"org.opencontainers.image.source": SOURCE_URL,
                "org.opencontainers.image.revision": manifest["commit"],
                "org.opencontainers.image.version": manifest["version"]}
    if (manifest["images"][service] not in (inspected.get("RepoDigests") or [])
            or any(labels.get(key) != value for key, value in expected.items())):
        raise ReleaseError("INVALID_RELEASE_IMAGE")
