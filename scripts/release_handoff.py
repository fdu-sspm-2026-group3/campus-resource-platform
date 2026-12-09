#!/usr/bin/env python3
"""生成经过 GitHub 核验的正式版本交接包，不执行部署。"""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from release_artifact import GitHub, trusted
from release_manifest import ReleaseError, SERVICES, refresh, source, version_checked

ROOT = Path(__file__).resolve().parents[1]
MIGRATION = re.compile(r"services/([^/]+)/src/main/resources/db/migration/((?:V[0-9][^/]*|R__[^/]+)\.sql)\Z")


def git_bytes(root, *args):
    try:
        result = subprocess.run(["git", *args], cwd=root, capture_output=True, timeout=30)
        if result.returncode:
            raise ReleaseError("RELEASE_MIGRATIONS_UNAVAILABLE")
        return result.stdout
    except (OSError, subprocess.TimeoutExpired):
        raise ReleaseError("RELEASE_MIGRATIONS_UNAVAILABLE") from None


def migrations(root, commit):
    rows = {}
    covered = set()
    try:
        for entry in git_bytes(root, "ls-tree", "-rz", commit, "--", "services").split(b"\0"):
            if not entry:
                continue
            metadata, raw_path = entry.split(b"\t", 1)
            path = raw_path.decode("utf-8")
            match = MIGRATION.fullmatch(path)
            if not match or match[1] not in SERVICES:
                continue
            mode, kind, oid = metadata.decode("ascii").split()
            if mode not in ("100644", "100755") or kind != "blob":
                raise ReleaseError("INVALID_RELEASE_MIGRATION")
            raw = git_bytes(root, "cat-file", "blob", oid)
            if len(raw) > 2 * 1024 * 1024:
                raise ReleaseError("RELEASE_MIGRATION_TOO_LARGE")
            rows[path] = "sha256:" + hashlib.sha256(raw).hexdigest()
            if match[2].startswith("V"):
                covered.add(match[1])
    except (ValueError, UnicodeError):
        raise ReleaseError("INVALID_RELEASE_MIGRATION") from None
    if covered != set(SERVICES) - {"web"}:
        raise ReleaseError("RELEASE_MIGRATIONS_INCOMPLETE")
    return dict(sorted(rows.items()))


def verified(root, version, run_id, request):
    version_checked(version)
    if type(run_id) is not int or run_id <= 0:
        raise ReleaseError("INVALID_RELEASE_CI_RUN")
    manifest = trusted(root, version, run_id, request)
    raw = json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return {"manifest": manifest, "manifestSha256": "sha256:" + hashlib.sha256(raw).hexdigest(),
            "migrations": migrations(root, manifest["commit"])}


def build(root, version, run_id, rollback_version=None, rollback_run_id=None, request=None):
    request = request or GitHub().request
    target = verified(root, version, run_id, request)
    previous = None
    if rollback_version is not None or rollback_run_id is not None:
        if rollback_version is None or rollback_run_id is None:
            raise ReleaseError("ROLLBACK_RELEASE_PAIR_REQUIRED")
        previous = verified(root, rollback_version, rollback_run_id, request)
        if source(root, version) == source(root, rollback_version):
            raise ReleaseError("ROLLBACK_RELEASE_MUST_DIFFER")
        if target["migrations"] != previous["migrations"]:
            raise ReleaseError("ROLLBACK_MIGRATIONS_DIFFER")
    return {"schemaVersion": 1, "release": target, "rollback": previous,
            "rollbackPolicy": "identical-migrations-only"}


def write(path, data):
    try:
        descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, "w", encoding="utf-8") as stream:
            json.dump(data, stream, ensure_ascii=False, sort_keys=True, indent=2)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
    except FileExistsError:
        raise ReleaseError("RELEASE_HANDOFF_OUTPUT_EXISTS") from None
    except OSError:
        raise ReleaseError("RELEASE_HANDOFF_OUTPUT_UNAVAILABLE") from None


def run_id(name, optional=False):
    raw = os.getenv(name)
    if not raw and optional:
        return None
    if not raw or not re.fullmatch(r"[1-9][0-9]*", raw):
        raise ReleaseError("INVALID_RELEASE_CI_RUN")
    return int(raw)


def main():
    try:
        version = version_checked(os.getenv("VERSION"))
        previous = os.getenv("ROLLBACK_VERSION") or None
        refresh(ROOT, version)
        if previous is not None:
            refresh(ROOT, version_checked(previous))
        data = build(ROOT, version, run_id("RELEASE_RUN_ID"),
                     previous, run_id("ROLLBACK_RUN_ID", True))
        output = os.getenv("RELEASE_HANDOFF_OUTPUT")
        if not output:
            raise ReleaseError("RELEASE_HANDOFF_OUTPUT_REQUIRED")
        write(Path(output), data)
        print("RELEASE_HANDOFF_READY version=" + data["release"]["manifest"]["version"]
              + " manifest=" + data["release"]["manifestSha256"])
        return 0
    except ReleaseError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except Exception:
        print("RELEASE_HANDOFF_FAILED", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
