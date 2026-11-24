"""Render and validate the actual production Compose model before pulling or starting images."""
import json
import os
from pathlib import Path
import subprocess
from identity_secret_files import TOKEN_NAMES
from release_manifest import SERVICES, ReleaseError

PORTS = {"d-identity": 38084, "d-space": 38085, "d-notify": 38086, "m1-seat": 38081,
         "m2-room": 38082, "m3-ticket": 38083, "web": 38080, "postgres": 35432}


def checked(root, model, manifest):
    if (model.get("name") != "csp-prod" or set(model.get("services", {})) != set(SERVICES) | {"postgres"}
            or set(model.get("networks", {})) != {"csp"}
            or model["networks"]["csp"].get("name") != "csp-prod_csp"
            or model["networks"]["csp"].get("external")
            or set(model.get("volumes", {})) != {"pgdata"}
            or model["volumes"]["pgdata"].get("name") != "csp-prod-pgdata"
            or model["volumes"]["pgdata"].get("external")):
        raise ReleaseError("INVALID_PRODUCTION_ISOLATION")
    for name, service in model["services"].items():
        if ("build" in service or service.get("command") is not None or service.get("entrypoint") is not None
                or set(service.get("networks", {})) != {"csp"}):
            raise ReleaseError("INVALID_PRODUCTION_SOURCE_OVERRIDE")
        for field in ("privileged", "cap_add", "devices", "pid", "ipc", "network_mode", "userns_mode",
                      "configs", "secrets", "volumes_from"):
            if service.get(field):
                raise ReleaseError("INVALID_PRODUCTION_SOURCE_OVERRIDE")
        ports = service.get("ports", [])
        target = 5432 if name == "postgres" else 80 if name == "web" else 8080
        if (len(ports) != 1 or ports[0].get("target") != target
                or str(ports[0].get("published")) != str(PORTS[name])):
            raise ReleaseError("INVALID_PRODUCTION_ISOLATION")
        environment = service.get("environment", {})
        if any(key in environment for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "LD_PRELOAD",
                                              "LD_LIBRARY_PATH", "BASH_ENV", "LOADER_PATH")):
            raise ReleaseError("INVALID_PRODUCTION_SOURCE_OVERRIDE")
        if name == "postgres":
            if service.get("image") != "postgres:16-alpine" or environment.get("DB_SUFFIX") != "prod":
                raise ReleaseError("INVALID_PRODUCTION_ISOLATION")
            mounts = service.get("volumes", [])
            if len(mounts) != 2:
                raise ReleaseError("INVALID_PRODUCTION_ISOLATION")
            for mount in mounts:
                if mount.get("target") == "/var/lib/postgresql/data":
                    valid = mount.get("type") == "volume" and mount.get("source") == "pgdata"
                else:
                    valid = (mount.get("type") == "bind" and mount.get("target") == "/docker-entrypoint-initdb.d"
                             and mount.get("source") == str(root / "infra/docker/postgres/init") and mount.get("read_only"))
                if not valid:
                    raise ReleaseError("INVALID_PRODUCTION_ISOLATION")
            continue
        if service.get("image") != manifest["images"][name]:
            raise ReleaseError("UNVERIFIED_PRODUCTION_IMAGE")
        if name != "web":
            expected_db = "db_" + ({"m1-seat": "m1", "m2-room": "m2", "m3-ticket": "m3"}.get(name)
                                  or name.replace("-", "_")) + "_prod"
            if (environment.get("SPRING_PROFILES_ACTIVE") != "prod" or environment.get("DB_NAME") != expected_db
                    or environment.get("DB_HOST") != "postgres" or str(environment.get("DB_PORT")) != "5432"
                    or environment.get("GIT_COMMIT_ID") != manifest["commit"]
                    or environment.get("GIT_COMMIT_BRANCH") != "main"):
                raise ReleaseError("INVALID_PRODUCTION_ISOLATION")
        for mount in service.get("volumes", []):
            if (name != "d-identity" or mount.get("type") != "bind" or not mount.get("read_only")
                    or mount.get("bind", {}).get("create_host_path") is not False
                    or mount.get("target") not in ("/home/csp/.csp/identity", "/home/csp/.csp/identity-receipts")):
                raise ReleaseError("INVALID_PRODUCTION_SOURCE_OVERRIDE")
    return model


def render(root, env_file, files, manifest, extra_env_files=()):
    root = Path(root).resolve()
    files = [Path(path).resolve() for path in files]
    required = [root / "infra/compose/docker-compose.base.yml", root / "infra/compose/docker-compose.prod.yml"]
    forbidden = {root / ("infra/compose/docker-compose." + name + ".yml") for name in ("dev", "test")}
    if (files[:2] != required or forbidden.intersection(files) or not all(path.is_file() for path in files)
            or not Path(env_file).is_file() or not all(Path(path).is_file() for path in extra_env_files)):
        raise ReleaseError("INVALID_COMPOSE_CONFIG")
    child = dict(os.environ, POSTGRES_DB_SUFFIX="prod", SPRING_PROFILES_ACTIVE="prod",
                 GIT_COMMIT_ID=manifest["commit"], GIT_COMMIT_BRANCH="main", IMAGE_TAG=manifest["version"])
    for key in TOKEN_NAMES | {"GITHUB_TOKEN", "GH_TOKEN"}:
        child.pop(key, None)
    for name in SERVICES:
        child["CSP_IMAGE_" + name.upper().replace("-", "_")] = manifest["images"][name]
    command = ["docker", "compose", "--env-file", str(env_file)]
    for path in extra_env_files:
        command += ["--env-file", str(path)]
    command += ["-p", "csp-prod"]
    for path in files:
        command += ["-f", str(path)]
    try:
        result = subprocess.run(command + ["config", "--format", "json"], cwd=root, env=child,
                                capture_output=True, text=True, timeout=30)
        if result.returncode:
            raise ReleaseError("INVALID_COMPOSE_CONFIG")
        model = checked(root, json.loads(result.stdout), manifest)
        for name in SERVICES:
            if name != "web":
                model["services"][name]["environment"]["INFO_APP_RELEASE"] = manifest["version"]
        return model
    except (OSError, ValueError, subprocess.TimeoutExpired):
        # Compose diagnostics and the JSON contain runtime secrets; never echo them.
        raise ReleaseError("INVALID_COMPOSE_CONFIG") from None
