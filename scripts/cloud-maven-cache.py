#!/usr/bin/env python3
"""Test-only Central bytes archive and same-policy BuildKit cache warm."""
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import io
import json
import os
import fcntl
from pathlib import Path
import re
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener
from cloud_config import ROOT, Failure, offline_values, outside_checkout
from cloud_log import run_build
from cloud_maven import policy
from cloud_oci import file_digest

CENTRAL = "https://repo.maven.apache.org/maven2/"
LIMIT = 134217728


def guard():
    if os.getenv("ENV") != "test" or os.getenv("CLOUD") != "1":
        raise Failure("MAVEN_CACHE_TEST_ONLY")


def candidate_poms(candidate):
    if not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", candidate or ""):
        raise Failure("MAVEN_CACHE_CANDIDATE_REQUIRED")
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=ROOT, stderr=subprocess.DEVNULL, timeout=15)
    paths = git("ls-tree", "-r", "--name-only", candidate).decode().splitlines()
    result = {name: git("show", candidate + ":" + name) for name in paths
              if name == "pom.xml" or re.fullmatch(r"services/[a-z0-9-]+/pom.xml", name)}
    if len(result) != 7 or "pom.xml" not in result:
        raise Failure("MAVEN_CACHE_CANDIDATE_POMS_REQUIRED")
    return result


def path_safe(name):
    return (isinstance(name, str) and re.fullmatch(r"[A-Za-z0-9_./-]+", name)
            and not name.startswith("/") and all(part not in ("", ".", "..") for part in name.split("/")))


def private_archive(value, writing=False):
    if not value or not Path(value).is_absolute():
        raise Failure("MAVEN_CACHE_ARCHIVE_REQUIRED")
    path = outside_checkout(value)
    parent = path.parent.stat()
    if ("test" not in path.parts or parent.st_uid != os.getuid()
            or stat.S_IMODE(parent.st_mode) != 0o700):
        raise Failure("UNSAFE_MAVEN_CACHE_ARCHIVE")
    if writing:
        if path.exists():
            raise Failure("MAVEN_CACHE_ARCHIVE_EXISTS")
    else:
        info = path.stat()
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1
                or stat.S_IMODE(info.st_mode) not in (0o400, 0o600) or info.st_size > 2147483648):
            raise Failure("UNSAFE_MAVEN_CACHE_ARCHIVE")
    return path


def central_files(repository):
    repository = outside_checkout(repository)
    result = {}
    for marker in repository.rglob("_remote.repositories"):
        if marker.is_symlink():
            continue
        for line in marker.read_text().splitlines():
            if line.startswith("#") or not line:
                continue
            name, separator, _ = line.partition("=")
            filename, arrow, source = name.partition(">")
            if not separator or not arrow or source != "central" or not filename.endswith((".jar", ".pom")):
                continue
            path = marker.parent / filename
            relative = str(path.relative_to(repository))
            if (not path_safe(relative) or "SNAPSHOT" in relative or path.is_symlink()
                    or any(part.is_symlink() for part in path.parents) or not path.is_file()
                    or path.stat().st_size > LIMIT):
                raise Failure("INVALID_MAVEN_CACHE_SOURCE")
            result[relative] = path
    if not result or len(result) > 15000:
        raise Failure("MAVEN_CACHE_SOURCE_REQUIRED")
    return result


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def official_digest(relative):
    if not path_safe(relative):
        raise Failure("INVALID_MAVEN_CACHE_SOURCE")
    digest = hashlib.sha256()
    start = time.monotonic()
    try:
        with build_opener(HTTPSHandler(), NoRedirect()).open(
                Request(CENTRAL + relative, headers={"User-Agent": "csp-test-cache/1"}), timeout=15) as response:
            total = 0
            while data := response.read(1048576):
                total += len(data)
                if total > LIMIT or time.monotonic() - start > 60:
                    raise Failure("MAVEN_CACHE_ARTIFACT_TOO_LARGE")
                digest.update(data)
    except OSError:
        raise Failure("MAVEN_CACHE_OFFICIAL_DOWNLOAD_FAILED") from None
    return digest.hexdigest()


def markers(files):
    groups = {}
    for relative in files:
        path = Path(relative)
        groups.setdefault(str(path.parent / "_remote.repositories"), []).append(path.name + ">central=\n")
    return {name: "".join(sorted(lines)).encode() for name, lines in groups.items()}


def export_cache():
    guard()
    candidate = os.getenv("CLOUD_CACHE_CANDIDATE")
    poms = candidate_poms(candidate)
    archive = private_archive(os.getenv("CLOUD_CACHE_ARCHIVE"), writing=True)
    sources = central_files(os.getenv("CLOUD_CACHE_REPOSITORY") or "")
    with tempfile.TemporaryDirectory(prefix=".cache-export-", dir=archive.parent) as temporary:
        folder = Path(temporary)
        def checked_copy(item):
            relative, source = item
            expected = official_digest(relative)
            data = source.read_bytes()
            if len(data) > LIMIT or hashlib.sha256(data).hexdigest() != expected:
                raise Failure("MAVEN_CACHE_OFFICIAL_MISMATCH")
            target = folder / "repository" / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            return relative, {"sha256": expected, "size": len(data)}
        files = {}
        with ThreadPoolExecutor(max_workers=8) as pool:
            futures = [pool.submit(checked_copy, item) for item in sources.items()]
            for future in as_completed(futures):
                relative, entry = future.result()
                files[relative] = entry
                if len(files) % 64 == 0:
                    print("CLOUD_MAVEN_CACHE verified=" + str(len(files)), flush=True)
        manifest = {"schema": 1, "source": CENTRAL, "candidate": candidate,
                    "poms": {name: hashlib.sha256(data).hexdigest() for name, data in poms.items()},
                    "files": files, "artifactCount": len(files)}
        extras = {"manifest.json": json.dumps(manifest, sort_keys=True).encode()}
        extras.update({"repository/" + name: data for name, data in markers(files).items()})
        packed = folder / "cache.tar"
        with tarfile.open(packed, "w") as output:
            for name, data in sorted(extras.items()):
                row = tarfile.TarInfo(name)
                row.size, row.mode = len(data), 0o600
                output.addfile(row, io.BytesIO(data))
            for relative in sorted(files):
                row = tarfile.TarInfo("repository/" + relative)
                row.size, row.mode = files[relative]["size"], 0o600
                with (folder / "repository" / relative).open("rb") as stream:
                    output.addfile(row, stream)
        packed.chmod(0o600)
        checksum = file_digest(packed)
        os.link(packed, archive)
    print("CLOUD_MAVEN_CACHE_EXPORTED count=" + str(len(files)) + " sha256=" + checksum)


def verify_cache(value, checksum, candidate, output):
    archive = private_archive(str(value))
    if not re.fullmatch(r"[a-f0-9]{64}", checksum or "") or file_digest(archive) != checksum:
        raise Failure("MAVEN_CACHE_SHA256_MISMATCH")
    poms = {name: hashlib.sha256(data).hexdigest() for name, data in candidate_poms(candidate).items()}
    with tarfile.open(archive, "r:") as bundle:
        rows = bundle.getmembers()
        if (len(rows) > 30001 or len({row.name for row in rows}) != len(rows)
                or any(not row.isfile() or not path_safe(row.name) or row.size > LIMIT for row in rows)):
            raise Failure("INVALID_MAVEN_CACHE_ARCHIVE")
        if "manifest.json" not in {row.name for row in rows} or bundle.getmember("manifest.json").size > 4194304:
            raise Failure("INVALID_MAVEN_CACHE_MANIFEST")
        manifest = json.load(bundle.extractfile("manifest.json"))
        if (manifest.get("schema") != 1 or manifest.get("source") != CENTRAL
                or manifest.get("candidate") != candidate or manifest.get("poms") != poms
                or not isinstance(manifest.get("files"), dict)
                or manifest.get("artifactCount") != len(manifest["files"]) or not manifest["files"]):
            raise Failure("MAVEN_CACHE_MANIFEST_MISMATCH")
        files = manifest["files"]
        if any(not path_safe(name) or not name.endswith((".jar", ".pom")) for name in files):
            raise Failure("INVALID_MAVEN_CACHE_MANIFEST")
        generated = markers(files)
        expected = {"manifest.json", *("repository/" + name for name in files),
                    *("repository/" + name for name in generated)}
        if {row.name for row in rows} != expected:
            raise Failure("INVALID_MAVEN_CACHE_MEMBERS")
        for relative, entry in files.items():
            data = bundle.extractfile("repository/" + relative).read()
            if entry != {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()}:
                raise Failure("MAVEN_CACHE_ARTIFACT_MISMATCH")
        for name, data in generated.items():
            if bundle.extractfile("repository/" + name).read() != data:
                raise Failure("MAVEN_CACHE_MARKER_MISMATCH")
        output = Path(output)
        output.mkdir(mode=0o700)
        for row in rows:
            if row.name == "manifest.json":
                continue
            target = output / row.name
            target.parent.mkdir(parents=True, exist_ok=True)
            with target.open("xb") as stream:
                stream.write(bundle.extractfile(row).read())
    return manifest


def cache_scope():
    if any(os.getenv("CLOUD_MAVEN_" + key) for key in ("MIRROR_URL", "TRUSTED_URLS", "SETTINGS_FILE")):
        raise Failure("MAVEN_CACHE_OFFICIAL_POLICY_REQUIRED")
    return policy("test")["args"]["CSP_MAVEN_CACHE_SCOPE"]


def source_files(candidate, output):
    paths = subprocess.check_output(["git", "ls-tree", "-r", "--name-only", candidate],
                                    cwd=ROOT, stderr=subprocess.DEVNULL, timeout=15).decode().splitlines()
    for name in paths:
        if name != "pom.xml" and not name.startswith("services/"):
            continue
        if not path_safe(name) or "target" in Path(name).parts:
            raise Failure("INVALID_MAVEN_CACHE_CANDIDATE_SOURCE")
        mode = subprocess.check_output(["git", "ls-tree", candidate, "--", name],
                                       cwd=ROOT, stderr=subprocess.DEVNULL, timeout=15).split()[0]
        if mode not in (b"100644", b"100755"):
            raise Failure("INVALID_MAVEN_CACHE_CANDIDATE_SOURCE")
        path = Path(output) / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(subprocess.check_output(["git", "show", candidate + ":" + name],
                                                cwd=ROOT, stderr=subprocess.DEVNULL, timeout=15))


def seed_dockerfile(scope):
    return ("FROM csp-cache-maven AS warm\nARG CSP_CACHE_REPLAY\n"
            "RUN --network=none --mount=type=bind,from=csp-cache-bundle,target=/tmp/csp_cache_bundle,readonly "
            "--mount=type=cache,id=" + scope + ",target=/root/.m2/repository,sharing=locked "
            'test -n "$CSP_CACHE_REPLAY" && cp -a /tmp/csp_cache_bundle/repository/. /root/.m2/repository/\n'
            "FROM warm AS coverage\nCOPY source/ /workspace/\nWORKDIR /workspace\n"
            "COPY maven-build.sh /opt/csp/maven-build.sh\n"
            "# Original bounded package compiles the exact candidate; no network.\n"
            "RUN --network=none --mount=type=cache,id=" + scope +
            ",target=/root/.m2/repository,sharing=locked "
            "MAVEN_ARGS=-o bash /opt/csp/maven-build.sh package\n")


def seed_cache():
    guard()
    archive = private_archive(os.getenv("CLOUD_CACHE_ARCHIVE"))
    checksum, candidate = os.getenv("CLOUD_CACHE_SHA256"), os.getenv("CLOUD_CACHE_CANDIDATE")
    scope = cache_scope()
    contexts = {}
    previous = {key: os.environ.get(key) for key in ("CLOUD_OFFLINE_TEST", "CLOUD_OFFLINE_ENV_FILE")}
    try:
        os.environ.update(CLOUD_OFFLINE_TEST="yes",
                          CLOUD_OFFLINE_ENV_FILE=os.getenv("CLOUD_CACHE_OFFLINE_ENV_FILE") or "")
        offline_values("test", set((os.getenv("CLOUD_CACHE_TRUSTED_REGISTRIES") or "").split(",")), contexts)
    finally:
        for key, value in previous.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
    if not contexts.get("MAVEN_IMAGE"):
        raise Failure("MAVEN_CACHE_TRUSTED_OCI_REQUIRED")
    state = outside_checkout(os.getenv("CLOUD_STATE_DIR") or "/var/lib/csp")
    lock = state / "deploy.lock"
    info = lock.stat()
    if not lock.is_file() or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o600:
        raise Failure("UNSAFE_MAVEN_CACHE_LOCK")
    descriptor = os.open(lock, os.O_RDWR | os.O_NOFOLLOW)
    with os.fdopen(descriptor, "r+") as stream:
        try:
            fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Failure("CLOUD_DEPLOYMENT_BUSY") from None
        run_seed(archive, checksum, candidate, contexts["MAVEN_IMAGE"], scope,
                 os.getenv("CLOUD_CACHE_BUILD_LOG_FILE"))


def run_seed(archive, checksum, candidate, context, scope, log):
    if not log:
        raise Failure("MAVEN_CACHE_BUILD_LOG_REQUIRED")
    with tempfile.TemporaryDirectory(prefix=".cache-seed-", dir=archive.parent) as temporary:
        folder = Path(temporary)
        manifest = verify_cache(archive, checksum, candidate, folder / "verified")
        source_files(candidate, folder / "source")
        build_script = subprocess.check_output(["git", "show", candidate + ":infra/docker/maven-build.sh"],
                                               cwd=ROOT, stderr=subprocess.DEVNULL, timeout=15)
        (folder / "maven-build.sh").write_bytes(build_script)
        dockerfile = folder / "Dockerfile"
        dockerfile.write_text(seed_dockerfile(scope))
        base = ["docker", "buildx", "build", "--platform", "linux/amd64", "--progress=plain",
                "--build-context", "csp-cache-maven=" + context,
                "--build-context", "csp-cache-bundle=" + str(folder / "verified"), "--file", str(dockerfile),
                "--build-arg", "CSP_CACHE_REPLAY=" + str(time.time_ns()),
                "--output", "type=cacheonly"]
        run_build(base + ["--target", "warm", str(folder)],
                  dict(os.environ), log_file=log, timeout=900)
        print("CLOUD_MAVEN_CACHE_SEEDED count=" + str(manifest["artifactCount"]) + " coverage=pending", flush=True)
        try:
            run_build(base + ["--target", "coverage", str(folder)],
                      dict(os.environ), log_file=log, timeout=900)
        except Failure:
            raise Failure("MAVEN_CACHE_COVERAGE_INCOMPLETE") from None
        print("CLOUD_MAVEN_CACHE_COVERAGE_READY candidate=" + candidate)


if __name__ == "__main__":
    try:
        guard()
        operation = sys.argv[1:]
        if operation == ["export"]:
            export_cache()
        elif operation == ["seed"]:
            seed_cache()
        elif operation == ["verify"]:
            archive = private_archive(os.getenv("CLOUD_CACHE_ARCHIVE"))
            with tempfile.TemporaryDirectory(prefix=".cache-verify-", dir=archive.parent) as folder:
                result = verify_cache(archive, os.getenv("CLOUD_CACHE_SHA256"),
                                      os.getenv("CLOUD_CACHE_CANDIDATE"), Path(folder) / "verified")
            print("CLOUD_MAVEN_CACHE_VERIFIED count=" + str(result["artifactCount"]))
        else:
            raise Failure("INVALID_MAVEN_CACHE_OPERATION")
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        sys.exit(1)
    except (OSError, ValueError, KeyError, TypeError, tarfile.TarError, subprocess.SubprocessError):
        print("MAVEN_CACHE_OPERATION_FAILED", file=sys.stderr)
        sys.exit(1)
