#!/usr/bin/env python3
"""Prepare and explicitly install a user watch unit; secrets are read only from private files."""
import argparse
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import time
from identity_credentials import Client, ENV_NAMES
from identity_secret_files import Api, Failure, path_checked, read_json, write_text

ROOT = Path(__file__).resolve().parents[1]


def safe_unit_path(value):
    path = Path(os.path.abspath(value))
    if not re.fullmatch(r"/[A-Za-z0-9_./-]+", str(path)) or ".." in path.parts:
        raise Failure("UNSAFE_WATCH_PATH")
    return path


def configuration(path):
    path = path_checked(path)
    data = read_json(path)
    allowed = {"environment", "service", "credentials_file", "token_file", "token_env_file",
               "base_url", "apply", "cycles", "compose_files", "env_file",
               "apply_mode", "apply_commit", "state_dir"}
    if set(data) - allowed:
        raise Failure("INVALID_WATCH_CONFIG")
    environment, service = data.get("environment"), data.get("service")
    if environment not in ("dev", "test", "prod") or service not in ENV_NAMES:
        raise Failure("INVALID_WATCH_CONFIG")
    if environment not in path.parts:
        raise Failure("WATCH_ENVIRONMENT_MISMATCH")
    apply = data.get("apply", False)
    cycles = data.get("cycles", 0)
    if type(apply) is not bool or type(cycles) is not int or cycles < 0:
        raise Failure("INVALID_WATCH_CONFIG")
    if environment == "prod" and apply:
        raise Failure("PRODUCTION_WATCH_AUTOAPPLY_FORBIDDEN")
    for name in ("credentials_file", "token_file", "token_env_file"):
        if not isinstance(data.get(name), str) or not Path(data[name]).is_absolute():
            raise Failure("INVALID_WATCH_CONFIG")
        value = path_checked(data.get(name), write=name != "credentials_file")
        if environment not in value.parts:
            raise Failure("WATCH_ENVIRONMENT_MISMATCH")
        data[name] = str(value)
    if len({str(path), *(data[name] for name in ("credentials_file", "token_file", "token_env_file"))}) != 4:
        raise Failure("SECRET_PATH_COLLISION")
    credentials = read_json(data["credentials_file"])
    if credentials.get("environment") != environment or credentials.get("service") != service:
        raise Failure("WATCH_CREDENTIALS_MISMATCH")
    if "base_url" in data:
        if not isinstance(data["base_url"], str):
            raise Failure("INVALID_WATCH_CONFIG")
        Api(data["base_url"])
    mode = data.get("apply_mode", "compose")
    if mode not in ("compose", "cloud-test"):
        raise Failure("INVALID_WATCH_CONFIG")
    if apply and mode == "cloud-test":
        from cloud_config import outside_checkout
        if environment != "test" or not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", data.get("apply_commit", "")):
            raise Failure("CLOUD_IDENTITY_TEST_ONLY")
        if not isinstance(data.get("state_dir"), str) or not Path(data["state_dir"]).is_absolute():
            raise Failure("WATCH_APPLY_CONFIG_REQUIRED")
        state = outside_checkout(data["state_dir"])
        if state.stat().st_uid != os.getuid() or state.stat().st_mode & 0o777 != 0o700:
            raise Failure("UNSAFE_CLOUD_LOCK_DIRECTORY")
        if "env_file" in data:
            env_file = path_checked(data["env_file"])
            if environment not in env_file.parts:
                raise Failure("WATCH_ENVIRONMENT_MISMATCH")
            data["env_file"] = str(env_file)
        data["state_dir"] = str(state)
    elif apply:
        if not isinstance(data.get("compose_files"), str) or not isinstance(data.get("env_file"), str):
            raise Failure("WATCH_APPLY_CONFIG_REQUIRED")
        env_file = path_checked(data["env_file"])
        if environment not in env_file.parts or str(env_file) in {
                str(path), data["credentials_file"], data["token_file"], data["token_env_file"]}:
            raise Failure("WATCH_ENVIRONMENT_MISMATCH")
        files = shlex.split(data["compose_files"])
        if not files or len(files) % 2 or any(files[i] != "-f" for i in range(0, len(files), 2)):
            raise Failure("WATCH_APPLY_CONFIG_REQUIRED")
        paths = [safe_unit_path(files[i]) for i in range(1, len(files), 2)]
        required = {ROOT / "infra/compose/docker-compose.base.yml",
                    ROOT / ("infra/compose/docker-compose." + environment + ".yml")}
        forbidden = {ROOT / ("infra/compose/docker-compose." + other + ".yml")
                     for other in ("dev", "test", "prod") if other != environment}
        if not required.issubset(paths) or forbidden.intersection(paths) or not all(p.is_file() for p in paths):
            raise Failure("WATCH_APPLY_CONFIG_REQUIRED")
        data["env_file"] = str(env_file)
    return path, data


def cloud_watch(client, data):
    from cloud_identity_apply import apply
    cycles, attempt = data.get("cycles", 0), 0
    while cycles == 0 or attempt < cycles:
        try:
            result, ttl = client.once("renew")
        except Failure as failure:
            if str(failure) not in {"CONNECTION_FAILED", "HTTP_500", "HTTP_502", "HTTP_503", "HTTP_504"}:
                raise
            print("CLOUD_IDENTITY_WATCH status=renewal-pending", flush=True)
            time.sleep(5)
            continue
        refresh_at = result["expiresAt"] - min(60, max(1, ttl / 4))
        while True:
            try:
                apply(data["service"], data["apply_commit"], data["state_dir"],
                      data["token_env_file"], data.get("env_file"))
                attempt += 1
                break
            except Failure as failure:
                if str(failure) not in {"CLOUD_DEPLOYMENT_BUSY", "CLOUD_IDENTITY_COMMAND_FAILED",
                                       "CLOUD_RUNNING_STACK_MISMATCH"}:
                    raise
                print("CLOUD_IDENTITY_WATCH status=pending reason=" + str(failure), flush=True)
                time.sleep(2)
                if time.time() >= refresh_at:
                    break
        if cycles == 0 or attempt < cycles:
            delay = refresh_at - time.time()
            if delay > 0:
                time.sleep(delay)


def unit_text(config, data, python):
    python = safe_unit_path(python)
    if not python.is_file():
        raise Failure("WATCH_PYTHON_REQUIRED")
    root = safe_unit_path(ROOT)
    script = root / "scripts/cloud-identity-watch.py"
    config = safe_unit_path(config)
    return (
        "[Unit]\nDescription=CSP identity watch " + data["environment"] + " " + data["service"] + "\n"
        "StartLimitIntervalSec=300\nStartLimitBurst=5\n\n[Service]\nType=simple\n"
        "WorkingDirectory=" + str(root) + "\n"
        "ExecStart=" + str(python) + " -B " + str(script) + " run --config " + str(config) + "\n"
        "Restart=on-failure\nRestartSec=10\nUMask=0077\nNoNewPrivileges=true\n"
        "LimitCORE=0\nTimeoutStopSec=15\n\n[Install]\nWantedBy=default.target\n"
    )


def unit_name(data):
    return "csp-identity-watch-" + data["environment"] + "-" + data["service"] + ".service"


def prepare(config, directory, python):
    config, data = configuration(config)
    directory = safe_unit_path(directory)
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if directory.is_symlink() or directory.stat().st_uid != os.getuid() or directory.stat().st_mode & 0o077:
        raise Failure("PRIVATE_WATCH_UNIT_DIRECTORY_REQUIRED")
    name = unit_name(data)
    output = path_checked(directory / name, write=True)
    write_text(output, unit_text(config, data, python))
    return output


def run_watch(config):
    _, data = configuration(config)
    # Drop inherited platform/runtime secrets before constructing the existing client.
    child = {name: value for name, value in os.environ.items() if name in
             ("PATH", "HOME", "TMPDIR", "DOCKER_HOST", "SSH_AUTH_SOCK")}
    child.update(IDENTITY_ENV=data["environment"], IDENTITY_SERVICE=data["service"],
                 IDENTITY_CREDENTIALS_FILE=data["credentials_file"], IDENTITY_TOKEN_FILE=data["token_file"],
                 IDENTITY_TOKEN_ENV_FILE=data["token_env_file"],
                 IDENTITY_APPLY="1" if data.get("apply") and data.get("apply_mode") != "cloud-test" else "0",
                 IDENTITY_WATCH_CYCLES=str(data.get("cycles", 0)))
    if "base_url" in data:
        child["IDENTITY_BASE_URL"] = data["base_url"]
    if data.get("apply") and data.get("apply_mode") != "cloud-test":
        child["COMPOSE_FILES"] = data["compose_files"]
        child["ENV_FILE"] = data["env_file"]
    previous = os.environ.copy()
    try:
        os.environ.clear()
        os.environ.update(child)
        client = Client()
        if data.get("apply") and data.get("apply_mode") == "cloud-test":
            cloud_watch(client, data)
        else:
            client.watch()
    finally:
        os.environ.clear()
        os.environ.update(previous)


def install(config):
    if sys.platform != "linux" or os.getuid() == 0:
        raise Failure("LINUX_NON_ROOT_USER_SERVICE_REQUIRED")
    selected = os.getenv("IDENTITY_WATCH_UNIT_FILE")
    if not selected:
        raise Failure("WATCH_UNIT_FILE_REQUIRED")
    unit = path_checked(selected)
    config, data = configuration(config)
    if unit.name != unit_name(data):
        raise Failure("WATCH_UNIT_NAME_MISMATCH")
    python = os.getenv("IDENTITY_WATCH_PYTHON") or sys.executable
    if unit.read_text() != unit_text(config, data, python):
        raise Failure("WATCH_UNIT_REVIEW_MISMATCH")
    home = Path.home()
    directory = home / ".config/systemd/user"
    # No root privileges, linger changes, credential values or production approvals here.
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    for part in (directory, directory.parent, directory.parent.parent):
        if part.is_symlink() or part.stat().st_uid != os.getuid() or part.stat().st_mode & 0o022:
            raise Failure("UNSAFE_USER_UNIT_DIRECTORY")
    target = directory / unit.name
    if target.is_symlink():
        raise Failure("UNSAFE_USER_UNIT_PATH")
    if target.exists() and (not target.is_file() or target.stat().st_uid != os.getuid()):
        raise Failure("UNSAFE_USER_UNIT_PATH")
    temporary = directory / ("." + target.name + ".tmp")
    descriptor = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(descriptor, "w") as stream:
            stream.write(unit.read_text())
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, target)
    finally:
        temporary.unlink(missing_ok=True)
    subprocess.run(["systemctl", "--user", "daemon-reload"], check=True, timeout=30)
    subprocess.run(["systemctl", "--user", "enable", "--now", target.name], check=True, timeout=30)
    print("WATCH_USER_UNIT_INSTALLED name=" + target.name)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=("prepare", "run", "install"))
    parser.add_argument("--config", required=True)
    arguments = parser.parse_args()
    try:
        if arguments.operation == "prepare":
            directory = os.getenv("IDENTITY_WATCH_UNIT_DIR")
            if not directory:
                raise Failure("WATCH_UNIT_DIRECTORY_REQUIRED")
            unit = prepare(arguments.config, directory, os.getenv("IDENTITY_WATCH_PYTHON") or sys.executable)
            print("WATCH_USER_UNIT_PREPARED path=" + str(unit) + " installed=false")
        elif arguments.operation == "run":
            run_watch(arguments.config)
        else:
            install(arguments.config)
    except (Failure, OSError, ValueError, subprocess.SubprocessError) as failure:
        print(str(failure) if isinstance(failure, Failure) else "WATCH_OPERATION_FAILED", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
