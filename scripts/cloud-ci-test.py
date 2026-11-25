#!/usr/bin/env python3
"""Map reviewed test-only runner paths after verifying an actual develop CI checkout."""
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]


def main():
    try:
        if (os.getenv("GITHUB_ACTIONS") != "true" or os.getenv("GITHUB_EVENT_NAME") != "push"
                or os.getenv("GITHUB_REF") != "refs/heads/develop"):
            raise ValueError("CLOUD_TEST_CI_EVENT_REQUIRED")
        sha = os.getenv("GITHUB_SHA", "")
        if not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", sha):
            raise ValueError("CLOUD_TEST_CI_COMMIT_REQUIRED")
        result = subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT,
                                capture_output=True, text=True, check=True, timeout=10)
        if result.stdout.strip() != sha:
            raise ValueError("CLOUD_TEST_CI_COMMIT_MISMATCH")
        enabled = os.getenv("TEST_CLOUD_OFFLINE_ENABLED") or "false"
        offline = os.getenv("TEST_CLOUD_OFFLINE_ENV_FILE") or ""
        if enabled not in ("true", "false") or bool(offline) != (enabled == "true"):
            raise ValueError("CLOUD_TEST_OFFLINE_CONFIG_REQUIRED")
        child = {key: value for key, value in os.environ.items()
                 if not key.startswith(("CLOUD_OFFLINE_", "CLOUD_MAVEN_")) and key not in
                 ("MAKEFLAGS", "MFLAGS", "MAKELEVEL", "CLOUD_KEY_PROBE_IMAGE", "CLOUD_BUILD_LOG_FILE",
                  "CLOUD_WATCH_DEPLOY_FILE")}
        child.update(ENV="test", CLOUD="1")
        if enabled == "true":
            child.update(CLOUD_OFFLINE_TEST="yes", CLOUD_OFFLINE_ENV_FILE=offline)
        for source, target in (("TEST_CLOUD_KEY_PROBE_IMAGE", "CLOUD_KEY_PROBE_IMAGE"),
                               ("TEST_CLOUD_BUILD_LOG_FILE", "CLOUD_BUILD_LOG_FILE"),
                               ("TEST_CLOUD_WATCH_DEPLOY_FILE", "CLOUD_WATCH_DEPLOY_FILE")):
            if os.getenv(source):
                child[target] = os.environ[source]
        for key in ("MIRROR_URL", "TRUSTED_URLS", "SETTINGS_FILE", "CONNECT_TIMEOUT_MS",
                    "READ_TIMEOUT_MS", "PHASE_TIMEOUT_SECONDS"):
            if os.getenv("TEST_CLOUD_MAVEN_" + key):
                child["CLOUD_MAVEN_" + key] = os.environ["TEST_CLOUD_MAVEN_" + key]
        result = subprocess.run(["make", "-f", "Makefile", "-f", "scripts/cloud-tools.mk",
                                 "cloud-deploy-test", "ENV=test", "CLOUD=1", "PYTHON=" + sys.executable],
                                cwd=ROOT, env=child, timeout=3660)
        return result.returncode
    except ValueError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except (OSError, subprocess.SubprocessError):
        print("CLOUD_TEST_CI_FAILED", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
