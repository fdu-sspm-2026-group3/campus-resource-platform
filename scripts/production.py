#!/usr/bin/env python3
"""Single production mutation entrypoint. No deployment starts before provenance and model checks."""
import sys
sys.dont_write_bytecode = True
import json
import hashlib
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
from release_artifact import GitHub, PREFIX, trusted
from release_manifest import SERVICES, ReleaseError, operator_checked, refresh, validate_image, version_checked
from production_model import render

ROOT = Path(__file__).resolve().parents[1]


def run(arguments, environment=None, input_text=None, timeout=240):
    try:
        result = subprocess.run(arguments, cwd=ROOT, env=environment, input=input_text,
                                capture_output=True, text=True, timeout=timeout)
        if result.returncode:
            raise ReleaseError("PRODUCTION_COMMAND_FAILED")
        return result.stdout
    except (OSError, subprocess.TimeoutExpired):
        raise ReleaseError("PRODUCTION_COMMAND_FAILED") from None


def write_config(path, model):
    # Compose 已转义配置中的美元符号，再次转义会改变运行时秘密。
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w") as stream:
        json.dump(model, stream)
        stream.flush()
        os.fsync(stream.fileno())


def execute(operation, services=None, extra_env_files=(), api=None, refresh_source=None, resolver=trusted):
    if os.getenv("RELEASE_APPROVED") != "yes":
        raise ReleaseError("PRODUCTION_APPROVAL_REQUIRED")
    if operation == "down":
        # 停止不引入新镜像，保留离线应急入口且不删除数据卷。
        operator_checked(ROOT)
        env_file = Path(os.getenv("RELEASE_ENV_FILE") or ROOT / "infra/compose/.env.prod")
        if not env_file.is_file():
            env_file = ROOT / "infra/compose/.env.example"
        child = dict(os.environ, POSTGRES_DB_SUFFIX="prod")
        run(["docker", "compose", "--env-file", str(env_file), "-p", "csp-prod",
             "-f", str(ROOT / "infra/compose/docker-compose.base.yml"),
             "-f", str(ROOT / "infra/compose/docker-compose.prod.yml"), "down"], child)
        print("PRODUCTION_STOPPED volumes=preserved")
        return
    version = version_checked(os.getenv("VERSION"))
    if operation not in ("up", "up-min", "up-db", "restart", "rollback", "migrate"):
        raise ReleaseError("INVALID_PRODUCTION_OPERATION")
    selected = list(services or SERVICES)
    if not selected or len(set(selected)) != len(selected) or any(name not in SERVICES for name in selected):
        raise ReleaseError("INVALID_RELEASE_SERVICE")
    (refresh_source or refresh)(ROOT, version)
    operator_checked(ROOT)
    api = api or GitHub()
    if os.getenv("GITHUB_ACTIONS") == "true":
        policy = api.request(PREFIX + "/environments/production")
        if not any(rule.get("type") == "required_reviewers" and rule.get("reviewers")
                   for rule in policy.get("protection_rules", [])):
            raise ReleaseError("PRODUCTION_REVIEWERS_NOT_CONFIGURED")
    raw_run_id = os.getenv("RELEASE_RUN_ID")
    try:
        run_id = int(raw_run_id) if raw_run_id else None
    except ValueError:
        raise ReleaseError("INVALID_RELEASE_CI_RUN") from None
    manifest = resolver(ROOT, version, run_id, api.request)
    reviewed = os.getenv("RELEASE_MANIFEST_SHA256")
    if reviewed:
        raw = json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode("utf-8")
        if reviewed != "sha256:" + hashlib.sha256(raw).hexdigest():
            raise ReleaseError("REVIEWED_RELEASE_MANIFEST_MISMATCH")
    env_file = Path(os.getenv("RELEASE_ENV_FILE") or ROOT / "infra/compose/.env.prod")
    raw_files = os.getenv("RELEASE_COMPOSE_FILES")
    if raw_files:
        parts = shlex.split(raw_files)
        if len(parts) % 2 or any(parts[i] != "-f" for i in range(0, len(parts), 2)):
            raise ReleaseError("INVALID_COMPOSE_CONFIG")
        files = [Path(parts[i]) for i in range(1, len(parts), 2)]
    else:
        files = [ROOT / "infra/compose/docker-compose.base.yml", ROOT / "infra/compose/docker-compose.prod.yml"]
    model = render(ROOT, env_file, files, manifest, extra_env_files)
    username = os.getenv("RELEASE_REGISTRY_USER") or os.getenv("GITHUB_ACTOR")
    if not username:
        raise ReleaseError("RELEASE_REGISTRY_USER_REQUIRED")
    with tempfile.TemporaryDirectory(prefix="csp-prod-") as folder:
        private = Path(folder)
        docker_config = private / "docker"
        docker_config.mkdir(mode=0o700)
        child = dict(os.environ, DOCKER_CONFIG=str(docker_config))
        for key in ("GH_TOKEN", "GITHUB_TOKEN"):
            child.pop(key, None)
        run(["docker", "login", "ghcr.io", "-u", username, "--password-stdin"], child, api.token)
        for name in selected if operation not in ("up", "up-db") else SERVICES:
            reference = manifest["images"][name]
            run(["docker", "pull", reference], child)
            try:
                inspected = json.loads(run(["docker", "image", "inspect", reference], child))
                if not isinstance(inspected, list) or len(inspected) != 1:
                    raise ReleaseError("INVALID_RELEASE_IMAGE")
                validate_image(manifest, name, inspected[0])
            except (ValueError, TypeError, KeyError):
                raise ReleaseError("INVALID_RELEASE_IMAGE") from None
        if operation in ("up", "up-min", "up-db"):
            run(["docker", "pull", model["services"]["postgres"]["image"]], child)
        frozen = private / "compose.json"
        write_config(frozen, model)
        compose = ["docker", "compose", "-p", "csp-prod", "-f", str(frozen)]
        arguments = ["up", "--wait", "--wait-timeout", "180", "-d", "--no-build", "--pull", "never"]
        if operation == "up-db":
            arguments += ["--no-deps", "postgres"]
        elif operation in ("restart", "rollback", "migrate"):
            arguments += ["--no-deps", "--force-recreate", *selected]
        elif operation == "up-min":
            run(compose + arguments + ["--no-deps", "postgres"], child)
            arguments += ["--no-deps", *selected]
        run(compose + arguments, child)
    print("PRODUCTION_APPLIED version=" + version + " commit=" + manifest["commit"])


def main():
    try:
        if len(sys.argv) != 2:
            raise ReleaseError("INVALID_PRODUCTION_OPERATION")
        operation = sys.argv[1]
        services = None
        if operation in ("up-min", "restart"):
            services = (os.getenv("RELEASE_SERVICES") or "m1-seat").split(",")
        execute(operation, services)
        return 0
    except ReleaseError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130
    except Exception:
        print("PRODUCTION_FAILED", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
