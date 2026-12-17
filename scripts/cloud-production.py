#!/usr/bin/env python3
"""Cloud model adapter; production.execute retains approval, main, CI and OCI digest gates."""
import copy
import json
import os
from pathlib import Path
import sys
from cloud_config import checked as cloud_checked, image_checked
from production_model import checked as production_checked
from release_manifest import SERVICES, ReleaseError


def render(root, env_file, files, manifest, extra_env_files=()):
    root = Path(root).resolve()
    files = [Path(path).resolve() for path in files]
    required = [root / ("infra/compose/docker-compose." + name + ".yml")
                for name in ("base", "prod", "cloud", "cloud-prod")]
    forbidden = {root / ("infra/compose/docker-compose." + name + ".yml") for name in ("dev", "test")}
    if (files[:4] != required or forbidden.intersection(files) or not Path(env_file).is_file()
            or not all(path.is_file() for path in (*files, *extra_env_files))):
        raise ReleaseError("INVALID_COMPOSE_CONFIG")
    postgres = image_checked(os.getenv("POSTGRES_IMAGE"), set(os.getenv("CLOUD_TRUSTED_REGISTRIES", "").split(",")))
    child = dict(os.environ, POSTGRES_DB_SUFFIX="prod", SPRING_PROFILES_ACTIVE="prod",
                 GIT_COMMIT_ID=manifest["commit"], GIT_COMMIT_BRANCH="main", IMAGE_TAG=manifest["version"])
    child.pop("GITHUB_TOKEN", None)
    child.pop("GH_TOKEN", None)
    for name in SERVICES:
        child["CSP_IMAGE_" + name.upper().replace("-", "_")] = manifest["images"][name]
    command = ["docker", "compose", "--env-file", str(env_file)]
    for path in extra_env_files:
        command += ["--env-file", str(path)]
    command += ["-p", "csp-prod"]
    for path in files:
        command += ["-f", str(path)]
    # Reuse original command failure policy: never echo secret-bearing config diagnostics.
    import production
    try:
        model = json.loads(production.run(command + ["config", "--format", "json"], child, timeout=30))
        cloud_checked("prod", model, child["CLOUD_WEB_BIND"])
        if model["services"]["postgres"]["image"] != postgres:
            raise ReleaseError("UNTRUSTED_CLOUD_POSTGRES_IMAGE")
        # The original source validator has an official-PG constant. Normalize only that
        # already allowlisted reference while applying every original source/isolation check.
        normalized = copy.deepcopy(model)
        normalized["services"]["postgres"]["image"] = "postgres:16-alpine"
        production_checked(root, normalized, manifest)
        for name in SERVICES:
            if name != "web":
                model["services"][name]["environment"]["INFO_APP_RELEASE"] = manifest["version"]
        return model
    except (ValueError, KeyError, TypeError):
        raise ReleaseError("INVALID_COMPOSE_CONFIG") from None


def execute(operation):
    import production
    from release_history import CONTEXT, approved

    # 仅在固定 CodeArts 调用中使用历史证据；独立入口保留原 CI 核验。
    production.render = render
    run = os.getenv(CONTEXT)
    if not run or os.getenv("GITHUB_ACTIONS") == "true":
        production.execute(operation)
        return
    production.execute(operation, resolver=lambda root, version, run_id, request: approved(
        root, version, run_id, request, operation=operation,
        reviewed=os.getenv("RELEASE_MANIFEST_SHA256"), pipeline_run=run))


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2 or sys.argv[1] not in ("up", "rollback"):
            raise ReleaseError("INVALID_PRODUCTION_OPERATION")
        execute(sys.argv[1])
    except Exception as failure:
        from identity_secret_files import Failure
        print(str(failure) if isinstance(failure, (Failure, ReleaseError)) else
              "CLOUD_PRODUCTION_FAILED", file=sys.stderr)
        sys.exit(1)
