#!/usr/bin/env python3
"""Publish exact main-tag source in CI and emit a small immutable release manifest."""
import sys
sys.dont_write_bytecode = True
import io
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
from release_artifact import GitHub, PREFIX, listed
from release_manifest import REPOSITORY, REGISTRY, SERVICES, SOURCE_URL, ReleaseError, refresh, source, validate, validate_image

ROOT = Path(__file__).resolve().parents[1]


def run(arguments, environment=None, input_text=None, timeout=900):
    try:
        result = subprocess.run(arguments, env=environment, input=input_text, capture_output=True,
                                text=True, timeout=timeout)
        if result.returncode:
            raise ReleaseError("RELEASE_BUILD_OR_PUSH_FAILED")
        return result.stdout
    except (OSError, subprocess.TimeoutExpired):
        raise ReleaseError("RELEASE_BUILD_OR_PUSH_FAILED") from None


def publish(root, version, output, api=None, run_command=None, refresh_source=None):
    root = Path(root).resolve()
    output = Path(output).resolve()
    if (os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("GITHUB_EVENT_NAME") != "push"
            or os.getenv("GITHUB_REF") != "refs/tags/" + version
            or os.getenv("GITHUB_REPOSITORY") != REPOSITORY or os.getenv("GITHUB_JOB") != "publish-images"):
        raise ReleaseError("CI_RELEASE_REQUIRED")
    if output.exists() or output.is_relative_to(root):
        raise ReleaseError("INVALID_RELEASE_OUTPUT")
    (refresh_source or refresh)(root, version)
    commit = source(root, version, checkout=True)
    if os.getenv("GITHUB_SHA") != commit:
        raise ReleaseError("RELEASE_CI_SOURCE_MISMATCH")
    try:
        run_id = int(os.environ["GITHUB_RUN_ID"])
        if run_id <= 0:
            raise ValueError()
    except (KeyError, ValueError):
        raise ReleaseError("INVALID_RELEASE_CI_RUN") from None
    api = api or GitHub()
    ci = api.request(PREFIX + "/actions/runs/" + str(run_id))
    if (ci.get("id") != run_id or ci.get("event") != "push" or ci.get("head_sha") != commit
            or ci.get("path") != ".github/workflows/ci.yml"
            or (ci.get("repository") or {}).get("full_name") != REPOSITORY
            or (ci.get("head_repository") or {}).get("full_name") != REPOSITORY):
        raise ReleaseError("INVALID_RELEASE_CI_SOURCE")
    jobs = list(listed(api.request, PREFIX + "/actions/runs/" + str(run_id) + "/jobs?filter=latest", "jobs"))
    if (not any(j.get("name") == "质量门禁" and j.get("conclusion") == "success" for j in jobs)
            or not any(j.get("name") == "发布标签镜像" and j.get("status") == "in_progress" for j in jobs)):
        raise ReleaseError("RELEASE_PUBLICATION_NOT_ALLOWED")
    username = os.getenv("GITHUB_ACTOR")
    if not username:
        raise ReleaseError("RELEASE_REGISTRY_USER_REQUIRED")
    runner = run_command or run
    manifest = {"schemaVersion": 1, "repository": REPOSITORY, "version": version,
                "commit": commit, "runId": run_id, "images": {}}
    with tempfile.TemporaryDirectory(prefix="csp-release-build-") as folder:
        private = Path(folder)
        context = private / "source"
        context.mkdir(mode=0o700)
        try:
            archived = subprocess.check_output(["git", "archive", "--format=tar", "refs/tags/" + version],
                                               cwd=root, stderr=subprocess.DEVNULL, timeout=30)
            with tarfile.open(fileobj=io.BytesIO(archived)) as archive:
                archive.extractall(context, filter="data")
        except (OSError, subprocess.SubprocessError, tarfile.TarError):
            raise ReleaseError("INVALID_RELEASE_ARCHIVE") from None
        docker_config = private / "docker"
        docker_config.mkdir(mode=0o700)
        child = dict(os.environ, DOCKER_CONFIG=str(docker_config))
        for key in ("GH_TOKEN", "GITHUB_TOKEN"):
            child.pop(key, None)
        runner(["docker", "login", "ghcr.io", "-u", username, "--password-stdin"], child, api.token)
        for name in SERVICES:
            print("BUILD_RELEASE service=" + name, flush=True)
            reference = REGISTRY + "/" + name + ":" + version
            dockerfile = context / ("infra/docker/web.Dockerfile" if name == "web" else "infra/docker/service.Dockerfile")
            command = ["docker", "build", "-f", str(dockerfile), "-t", reference,
                       "--label", "org.opencontainers.image.source=" + SOURCE_URL,
                       "--label", "org.opencontainers.image.revision=" + commit,
                       "--label", "org.opencontainers.image.version=" + version]
            if name != "web":
                command += ["--build-arg", "SERVICE=" + name]
            runner(command + [str(context)], child)
            runner(["docker", "push", reference], child)
            try:
                images = json.loads(runner(["docker", "image", "inspect", reference], child))
                image = images[0]
                digests = [digest for digest in image.get("RepoDigests", [])
                           if digest.startswith(REGISTRY + "/" + name + "@sha256:")]
                if len(digests) != 1:
                    raise ReleaseError("INVALID_RELEASE_IMAGE")
                manifest["images"][name] = digests[0]
                validate_image(manifest, name, image)
            except (ValueError, KeyError, IndexError, TypeError):
                raise ReleaseError("INVALID_RELEASE_IMAGE") from None
    validate(root, manifest, version, run_id)
    output.parent.mkdir(parents=True, exist_ok=True)
    descriptor = os.open(output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w") as stream:
        json.dump(manifest, stream, indent=2)
        stream.write("\n")
        stream.flush()
        os.fsync(stream.fileno())
    print("RELEASE_MANIFEST_READY version=" + version + " commit=" + commit)


def main():
    try:
        version = os.getenv("VERSION") or ""
        output = os.getenv("RELEASE_OUTPUT")
        if not output:
            raise ReleaseError("RELEASE_OUTPUT_REQUIRED")
        publish(ROOT, version, output)
        return 0
    except ReleaseError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130
    except Exception:
        print("RELEASE_PUBLICATION_FAILED", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
