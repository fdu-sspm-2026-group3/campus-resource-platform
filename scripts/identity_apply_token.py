#!/usr/bin/env python3
"""Apply an already written token overlay without rebuilding or touching dependencies."""
import os
from pathlib import Path
import shlex
import subprocess
import sys
from identity_secret_files import Failure, TOKEN_NAMES, path_checked, read_environment
from release_manifest import ReleaseError

ROOT = Path(__file__).resolve().parents[1]
NAMES = {"m1-seat": ("D_IDENTITY_AUDIT_TOKEN", "M1_CHECKIN_CONFIG_TOKEN", "D_NOTIFY_M1_TOKEN"),
         "d-space": ("D_SPACE_AUDIT_TOKEN",),
         "m2-room": ("M2_SERVICE_TOKEN",),
         "m3-ticket": ("M3_SERVICE_TOKEN", "D_NOTIFY_M3_TOKEN", "M3_IDENTITY_SERVICE_TOKEN")}


def main():
    try:
        service = os.getenv("IDENTITY_SERVICE")
        if service not in NAMES:
            raise Failure("UNWIRED_CONSUMER")
        environment = os.getenv("IDENTITY_SELECTED_ENV")
        if environment not in ("dev", "test", "prod"):
            raise Failure("INVALID_ENVIRONMENT")
        if environment == "prod" and os.getenv("IDENTITY_PROD_APPROVED") != "yes":
            raise Failure("PRODUCTION_APPROVAL_REQUIRED")
        overlay = path_checked(os.getenv("IDENTITY_TOKEN_ENV_FILE"))
        values = read_environment(overlay)
        if any(name not in values for name in NAMES[service]):
            raise Failure("MISSING_SERVICE_TOKEN")
        if len({values[name] for name in NAMES[service]}) != 1:
            raise Failure("SERVICE_TOKEN_MISMATCH")
        if environment == "prod":
            from production import execute
            execute("restart", [service], extra_env_files=[overlay])
            return 0
        base_env = os.getenv("IDENTITY_COMPOSE_ENV_FILE")
        project = os.getenv("IDENTITY_COMPOSE_PROJECT")
        if project != "csp-" + environment or not base_env or not Path(base_env).is_file():
            raise Failure("INVALID_COMPOSE_CONFIG")
        files = shlex.split(os.getenv("IDENTITY_COMPOSE_FILES") or "")
        if not files or len(files) % 2 or any(files[i] != "-f" for i in range(0, len(files), 2)):
            raise Failure("INVALID_COMPOSE_CONFIG")
        paths = [Path(files[i]).resolve() for i in range(1, len(files), 2)]
        required = {ROOT / "infra/compose/docker-compose.base.yml",
                    ROOT / ("infra/compose/docker-compose." + environment + ".yml")}
        forbidden = {ROOT / ("infra/compose/docker-compose." + other + ".yml")
                     for other in ("dev", "test", "prod") if other != environment}
        if not required.issubset(paths) or forbidden.intersection(paths) or not all(p.is_file() for p in paths):
            raise Failure("INVALID_COMPOSE_CONFIG")
        child_env = dict(os.environ)
        # Compose gives process variables precedence over --env-file; never keep a stale exported token.
        for key in TOKEN_NAMES:
            child_env.pop(key, None)
        command = ["docker", "compose", "--env-file", base_env, "--env-file", str(overlay),
                   "-p", project] + files + ["up", "--wait", "--wait-timeout", "120",
                                            "-d", "--no-build", "--no-deps", "--force-recreate", service]
        if subprocess.run(command, cwd=ROOT, env=child_env).returncode:
            raise Failure("APPLY_FAILED")
        print("APPLIED service=" + service)
        return 0
    except (Failure, ReleaseError) as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except (OSError, ValueError):
        print("CLIENT_ERROR", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
