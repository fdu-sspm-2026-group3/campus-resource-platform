#!/usr/bin/env python3
"""Serialize cloud deployments across checkouts and reuse trusted production entrypoints."""
from contextlib import nullcontext
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from cloud_config import (ROOT, Failure, build_contexts, checked, configuration, image_checked,
                          outside_checkout, render, run, secret_file)
from cloud_log import run_build
from cloud_lock import deployment_lock
from cloud_watch_deploy import watch_deployment
from cloud_maven import policy, apply as maven_apply


def host_checked(child):
    if sys.platform != "linux" or os.uname().machine != "x86_64":
        raise Failure("UBUNTU_2204_AMD64_REQUIRED")
    release = Path("/etc/os-release").read_text()
    if 'ID=ubuntu' not in release or 'VERSION_ID="22.04"' not in release:
        raise Failure("UBUNTU_2204_AMD64_REQUIRED")
    memory = re.search(r"MemTotal:\s+(\d+)", Path("/proc/meminfo").read_text())
    if not memory or int(memory[1]) < 15728640 or os.cpu_count() < 4:
        raise Failure("CLOUD_CAPACITY_TOO_SMALL")
    usage = shutil.disk_usage("/")
    if usage.total < 190 * 1024**3 or usage.free < 30 * 1024**3:
        raise Failure("CLOUD_DISK_TOO_SMALL")
    version = run(["docker", "compose", "version", "--short"], child).strip().lstrip("v")
    if not re.fullmatch(r"\d+\.\d+\.\d+(?:[-+].*)?", version):
        raise Failure("COMPOSE_2244_REQUIRED")
    if tuple(map(int, version.split("-")[0].split("+")[0].split("."))) < (2, 24, 4):
        raise Failure("COMPOSE_2244_REQUIRED")
    info = json.loads(run(["docker", "info", "--format", "{{json .}}"], child))
    if info.get("Architecture") != "x86_64" or info.get("OSType") != "linux":
        raise Failure("DOCKER_AMD64_REQUIRED")


def source_metadata(child):
    return {"GIT_COMMIT_ID": run(["git", "rev-parse", "HEAD"], child).strip(),
            "GIT_COMMIT_BRANCH": run(["git", "rev-parse", "--abbrev-ref", "HEAD"], child).strip()}


def execute(operation, environment):
    if os.getenv("CLOUD") != "1":
        raise Failure("CLOUD_OPT_IN_REQUIRED")
    if environment == "prod" and operation != "doctor" and os.getenv("APPROVED") != "yes":
        raise Failure("PRODUCTION_APPROVAL_REQUIRED")
    if operation not in ("doctor", "deploy", "rollback") or environment not in ("test", "prod"):
        raise Failure("INVALID_CLOUD_OPERATION")
    if operation == "rollback" and environment != "prod":
        raise Failure("INVALID_CLOUD_OPERATION")
    maven = policy(environment)
    child, files, env_file = configuration(environment)
    host_checked(child)
    if operation == "doctor":
        model = render(environment, child, files, env_file)
        if environment == "test":
            maven_apply(model, maven)
        print("CLOUD_READY environment=" + environment + " configuration=validated")
        return
    state = outside_checkout(os.getenv("CLOUD_STATE_DIR") or "/var/lib/csp")
    watches = watch_deployment(state) if environment == "test" else nullcontext(None)
    with watches as hook, deployment_lock(state / "deploy.lock"):
        if environment == "test":
            if hook:
                hook.before()
            # Always derive runtime source from this checked out commit.
            child.update(source_metadata(child))
            model = render(environment, child, files, env_file)
            for key in filter(None, child.get("CLOUD_OFFLINE_KEYS", "").split(",")):
                image = json.loads(run(["docker", "image", "inspect", child[key]], child))[0]
                if image.get("Id") != child[key] or image.get("Os") != "linux" or image.get("Architecture") != "amd64":
                    raise Failure("OFFLINE_IMPORTED_IMAGE_MISMATCH")
            command = ["docker", "compose", "--env-file", str(env_file), "-p", "csp-test"]
            for path in files:
                command += ["-f", str(path)]
            # Compose build parallelism is one; limits apply to runtime, not build stages.
            contexts = json.loads(child.get("CLOUD_OFFLINE_CONTEXTS", "{}"))
            if contexts or maven:
                model = build_contexts(model, contexts)
                model = maven_apply(model, maven)
                with tempfile.TemporaryDirectory(prefix=".csp-cloud-build-", dir=state) as temporary:
                    frozen = Path(temporary) / "compose.json"
                    with frozen.open("x") as stream:
                        os.chmod(frozen, 0o600)
                        json.dump(model, stream)
                    run_build(["docker", "compose", "-p", "csp-test", "-f", str(frozen), "up", "-d",
                               "--build", "--wait", "--wait-timeout", "300"], child,
                              log_file=os.getenv("CLOUD_BUILD_LOG_FILE"), timeout=3600)
            else:
                run_build(command + ["up", "-d", "--build", "--wait", "--wait-timeout", "300"], child,
                          log_file=os.getenv("CLOUD_BUILD_LOG_FILE"), timeout=3600)
            run([sys.executable, "-B", str(ROOT / "scripts/check-deploy-version.py"), "test",
                 child["GIT_COMMIT_ID"]], child, timeout=60)
            if hook:
                hook.success(child["GIT_COMMIT_ID"])
        else:
            model = render(environment, child, files, env_file)
            child.update(RELEASE_APPROVED="yes", RELEASE_ENV_FILE=str(env_file),
                         RELEASE_COMPOSE_FILES=child["COMPOSE_FILES"])
            # Secrets remain environment values, never shell text or command-line arguments.
            result = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/cloud-production.py"),
                                     "rollback" if operation == "rollback" else "up"],
                                    env=child, cwd=ROOT, timeout=3600)
            if result.returncode:
                raise Failure("CLOUD_PRODUCTION_FAILED")
    print("CLOUD_DEPLOYED environment=" + environment + " operation=" + operation)


if __name__ == "__main__":
    try:
        if len(sys.argv) != 3:
            raise Failure("INVALID_CLOUD_OPERATION")
        execute(sys.argv[1], sys.argv[2])
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        sys.exit(1)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        print("CLOUD_OPERATION_FAILED", file=sys.stderr)
        sys.exit(1)
