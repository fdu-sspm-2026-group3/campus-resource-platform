#!/usr/bin/env python3
"""供受控 CodeArts 审核后任务使用的专用 SSH 命令入口。"""
import json
import fcntl
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
from release_manifest import ReleaseError, SOURCE_URL

SOURCE = Path("/home/csp-runner/private/codearts-release/source")
CREDENTIAL = Path("/home/csp-runner/private/codearts-release/github.json")
COMMAND = re.compile(
    r"(release|rollback) (v(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)) "
    r"([1-9][0-9]{0,19}) (sha256:[0-9a-f]{64})\Z")


def parse(command):
    match = COMMAND.fullmatch(command) if isinstance(command, str) else None
    if not match:
        raise ReleaseError("INVALID_CODEARTS_RELEASE_COMMAND")
    return match[1], match[2], int(match[3]), match[4]


def safe_path(path):
    path = Path(os.path.abspath(path))
    if any(part.is_symlink() for part in (path, *path.parents)):
        raise ReleaseError("UNSAFE_CODEARTS_RELEASE_PATH")
    return path


def credentials(path):
    try:
        path = safe_path(path)
        info, parent = path.stat(), path.parent.stat()
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or stat.S_IMODE(info.st_mode) not in (0o600, 0o400)
                or info.st_size > 65536 or parent.st_uid != os.getuid()
                or stat.S_IMODE(parent.st_mode) != 0o700):
            raise ReleaseError("UNSAFE_CODEARTS_RELEASE_CREDENTIALS")
        data = json.loads(path.read_text())
        if (not isinstance(data, dict) or not isinstance(data.get("token"), str)
                or not data["token"] or any(c.isspace() for c in data["token"])
                or not isinstance(data.get("username"), str)
                or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,38}", data["username"])):
            raise ReleaseError("INVALID_CODEARTS_RELEASE_CREDENTIALS")
        return data
    except (OSError, ValueError):
        raise ReleaseError("CODEARTS_RELEASE_CREDENTIALS_REQUIRED") from None


def run(args, root, env, timeout=120):
    try:
        result = subprocess.run(args, cwd=root, env=env, capture_output=True,
                                text=True, timeout=timeout)
        if result.returncode:
            raise ReleaseError("CODEARTS_RELEASE_COMMAND_FAILED")
        return result.stdout
    except (OSError, subprocess.TimeoutExpired):
        raise ReleaseError("CODEARTS_RELEASE_COMMAND_FAILED") from None


def execute(command, root=SOURCE, credential=CREDENTIAL):
    operation, version, run_id, digest = parse(command)
    root = safe_path(root)
    if not root.is_dir():
        raise ReleaseError("CODEARTS_RELEASE_SOURCE_REQUIRED")
    data = credentials(credential)
    descriptor = os.open(root.parent / ".codearts-source.lock",
                         os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "r+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        apply(operation, version, run_id, digest, root, data)


def apply(operation, version, run_id, digest, root, data, pipeline_run=None):
    # SSH 请求只能选择发布版本；路径、Compose、环境和凭据由受控入口决定。
    env = {key: os.environ[key] for key in
           ("HOME", "PATH", "LANG", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS")
           if key in os.environ}
    env.update(GIT_TERMINAL_PROMPT="0", GCM_INTERACTIVE="never", TMPDIR="/var/tmp")
    # 更新前先验证本地来源与洁净状态，避免向错误远端发出认证或带入被修改的入口。
    origin = run(["git", "remote", "get-url", "origin"], root, env).strip()
    if origin not in (SOURCE_URL, SOURCE_URL + ".git"):
        raise ReleaseError("WRONG_RELEASE_REPOSITORY")
    if run(["git", "status", "--porcelain", "--untracked-files=all"], root, env).strip():
        raise ReleaseError("DIRTY_RELEASE_SOURCE")
    # 私有仓库读取令牌只进入进程环境，不写入 Git 配置或命令参数。
    env.update(GH_TOKEN=data["token"], GIT_CONFIG_COUNT="2",
               GIT_CONFIG_KEY_0="credential.helper", GIT_CONFIG_VALUE_0="",
               GIT_CONFIG_KEY_1="credential.https://github.com.helper",
               GIT_CONFIG_VALUE_1='!f() { echo username=x-access-token; echo password="$GH_TOKEN"; }; f')
    run(["git", "fetch", "--no-tags", "origin", "refs/heads/main:refs/remotes/origin/main"], root, env)
    run(["git", "checkout", "--detach", "refs/remotes/origin/main"], root, env)
    env.update(CLOUD="1", CLOUD_STATE_DIR="/var/lib/csp",
               CLOUD_ENV_FILE="/var/lib/csp/prod/cloud.env",
               CLOUD_TOKEN_ENV_FILE="/var/lib/csp/prod/tokens.env",
               IDENTITY_KEY_DIRECTORY="/var/lib/csp/prod/rsa",
               IDENTITY_RECEIPT_KEY_DIRECTORY="/var/lib/csp/prod/receipts",
               GH_TOKEN=data["token"], RELEASE_REGISTRY_USER=data["username"],
               RELEASE_MANIFEST_SHA256=digest)
    if pipeline_run is not None:
        from release_history import CONTEXT, PINS
        if version in PINS:
            env[CONTEXT] = pipeline_run
    probe = data.get("keyProbeImage")
    if probe is not None:
        if not isinstance(probe, str) or not re.fullmatch(r"sha256:[0-9a-f]{64}", probe):
            raise ReleaseError("INVALID_CODEARTS_KEY_PROBE_IMAGE")
        env["CLOUD_KEY_PROBE_IMAGE"] = probe
    target = "cloud-deploy-prod" if operation == "release" else "cloud-rollback"
    # APPROVED 表示调用位于审核后的执行任务，不是本脚本产生了审批证明。
    output = run(["make", "-f", "Makefile", "-f", "scripts/cloud-tools.mk", target,
                  "ENV=prod", "APPROVED=yes", "VERSION=" + version,
                  "RELEASE_RUN_ID=" + str(run_id)], root, env, timeout=3700)
    # 输出只保留本入口稳定的结果，底层异常不携带配置或秘密。
    if "CLOUD_DEPLOYED environment=prod" not in output:
        raise ReleaseError("CODEARTS_RELEASE_RESULT_UNCONFIRMED")
    print("CODEARTS_RELEASE_APPLIED operation=" + operation + " version=" + version
          + " run=" + str(run_id) + " manifest=" + digest)


def main():
    try:
        if len(sys.argv) != 2:
            raise ReleaseError("INVALID_CODEARTS_RELEASE_COMMAND")
        execute(sys.argv[1])
        return 0
    except ReleaseError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except Exception:
        print("CODEARTS_RELEASE_FAILED", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
