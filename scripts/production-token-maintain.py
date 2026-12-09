#!/usr/bin/env python3
"""已核验生产发布之后登记、准备及显式安装凭据维护。"""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from cloud_lock import deployment_lock
from codearts_pipeline import load
from codearts_runtime import SOURCE, observe, session
from identity_secret_files import Api, Failure, locked, read_json, update_environment, write_json, write_text
from production_token_maintenance import CONSUMERS, desired, identity, login, registration, without_tokens
from production_token_runtime import command, rebuild, running, snapshot

PRIVATE = Path("/var/lib/csp/prod")
STATE = PRIVATE / "token-maintenance.json"
LOCK = Path("/var/lib/csp/deploy.lock")
UNIT = "csp-production-token-maintenance.service"
TOOLS = ("production-token-maintain.py", "production_token_maintenance.py", "production_token_runtime.py")


def operator():
    if sys.platform != "linux" or os.getuid() != 1000:
        raise Failure("PRODUCTION_MAINTENANCE_OPERATOR_REQUIRED")
    if os.environ.get("IDENTITY_APPLY") in ("1", "yes") or os.environ.get("RELEASE_APPROVED"):
        raise Failure("PRODUCTION_MAINTENANCE_NO_RELEASE_OVERRIDES")


def source_proof():
    if Path(__file__).resolve().parent != SOURCE / "scripts":
        raise Failure("PRODUCTION_MAINTENANCE_SOURCE_REQUIRED")
    if command(["git", "-C", str(SOURCE), "status", "--porcelain", "--untracked-files=all"]).strip():
        raise Failure("PRODUCTION_MAINTENANCE_DIRTY_SOURCE")
    commit = command(["git", "-C", str(SOURCE), "rev-parse", "HEAD"]).strip()
    command(["git", "-C", str(SOURCE), "merge-base", "--is-ancestor", commit, "origin/main"])
    return {"commit": commit, "tools": {name: hashlib.sha256(
        (SOURCE / "scripts" / name).read_bytes()).hexdigest() for name in TOOLS}}


def accounts():
    return {service: read_json(PRIVATE / (service + ".json")) for service in CONSUMERS}


def active():
    result = subprocess.run(["systemctl", "--user", "is-active", UNIT], capture_output=True,
                            text=True, timeout=10)
    if result.returncode not in (0, 3, 4):
        raise Failure("PRODUCTION_MAINTENANCE_UNIT_STATUS_FAILED")
    return result.returncode == 0


def register(run):
    if active():
        raise Failure("PRODUCTION_MAINTENANCE_STOP_REQUIRED")
    with session() as (root, _), deployment_lock(LOCK):
        record = load(SOURCE.parent / "runs", run)
        actual = observe(root)
        manifest = record["handoff"]["release"]["manifest"]
        items = running(manifest)
        models = {s: snapshot(items[s], s) for s in CONSUMERS}
        registered = registration(record, actual, models, accounts())
        registered.update(source=source_proof(), registeredAt=int(time.time()), expires={})
        write_json(STATE, registered)
    print("PRODUCTION_MAINTENANCE_REGISTERED run=" + run + " installed=false")


def cycle():
    # 与发布入口使用同一源码锁及部署锁顺序，维护过程中不切换checkout。
    with deployment_lock(SOURCE.parent / ".codearts-source.lock"), deployment_lock(LOCK), locked(STATE):
        registered = read_json(STATE)
        if registered.get("source") != source_proof():
            raise Failure("PRODUCTION_MAINTENANCE_SOURCE_CHANGED")
        record = load(SOURCE.parent / "runs", registered["codeartsRun"])
        if record.get("status") != "VERIFIED" or record["handoff"]["release"]["manifest"] != registered["manifest"]:
            raise Failure("PRODUCTION_MAINTENANCE_RELEASE_CHANGED")
        before = running(registered["manifest"])
        credentials = accounts()
        # 任一消费者漂移都先拒绝，不能先更新部分服务后才发现另一服务变化。
        for service in CONSUMERS:
            if identity(credentials[service]) != registered["identities"][service]:
                raise Failure("PRODUCTION_MAINTENANCE_IDENTITY_CHANGED")
            if without_tokens(snapshot(before[service], service), service) != without_tokens(
                    registered["models"][service], service):
                raise Failure("PRODUCTION_MAINTENANCE_CONFIGURATION_DRIFT")
        api = Api("http://127.0.0.1:38084/api/d/identity/v1")
        responses = {s: login(api, credentials[s]) for s in CONSUMERS}
        changes = {s: desired(registered, s, responses[s], snapshot(before[s], s)) for s in CONSUMERS}
        for service in CONSUMERS:
            model, expiry = changes[service]
            current = running(registered["manifest"])
            if snapshot(current[service], service) != snapshot(before[service], service):
                raise Failure("PRODUCTION_MAINTENANCE_CONFIGURATION_DRIFT")
            from identity_credentials import ENV_NAMES
            token = model["services"][service]["environment"][ENV_NAMES[service][0]]
            update_environment(PRIVATE / "tokens.env", ENV_NAMES[service], token)
            with tempfile.TemporaryDirectory(prefix=".token-maintenance-", dir=PRIVATE) as folder:
                rebuild(model, service, Path(folder) / "compose.json")
            after = running(registered["manifest"])
            if (after[service]["Image"] != current[service]["Image"]
                    or snapshot(after[service], service) != model
                    or any(after[s]["Id"] != current[s]["Id"] for s in current if s != service)):
                raise Failure("PRODUCTION_MAINTENANCE_POSTCHECK_FAILED")
            registered["models"][service] = model
            registered["expires"][service] = expiry
            write_json(STATE, registered)
            print("PRODUCTION_MAINTENANCE_UPDATED service=" + service + " expiresAt=" + str(expiry), flush=True)
        registered["lastVerifiedAt"] = int(time.time())
        write_json(STATE, registered)
        return min(registered["expires"].values()) - 300


def watch():
    while True:
        try:
            next_refresh = cycle()
        except Failure as failure:
            if str(failure) != "CLOUD_DEPLOYMENT_BUSY":
                raise
            print("PRODUCTION_MAINTENANCE_PENDING reason=CLOUD_DEPLOYMENT_BUSY", flush=True)
            time.sleep(5)
            continue
        time.sleep(max(1, next_refresh - time.time()))


def unit_text():
    return ("[Unit]\nDescription=CSP verified production token maintenance\n\n"
            "[Service]\nType=simple\nWorkingDirectory=" + str(SOURCE) + "\n"
            "ExecStart=/usr/bin/python3 -B " + str(SOURCE / "scripts" / TOOLS[0]) + " watch\n"
            "Restart=no\nUMask=0077\nNoNewPrivileges=true\nLimitCORE=0\nTimeoutStopSec=200\n\n"
            "[Install]\nWantedBy=default.target\n")


def prepare():
    registered = read_json(STATE)
    if registered["source"] != source_proof():
        raise Failure("PRODUCTION_MAINTENANCE_SOURCE_CHANGED")
    write_text(PRIVATE / UNIT, unit_text())
    print("PRODUCTION_MAINTENANCE_UNIT_PREPARED installed=false")


def install():
    if active() or (PRIVATE / UNIT).read_text() != unit_text():
        raise Failure("PRODUCTION_MAINTENANCE_UNIT_REVIEW_REQUIRED")
    registered = read_json(STATE)
    if registered["source"] != source_proof():
        raise Failure("PRODUCTION_MAINTENANCE_SOURCE_CHANGED")
    running(registered["manifest"])
    directory = Path.home() / ".config/systemd/user"
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    for part in (directory, directory.parent, directory.parent.parent):
        if part.is_symlink() or part.stat().st_uid != os.getuid() or part.stat().st_mode & 0o022:
            raise Failure("PRODUCTION_MAINTENANCE_UNSAFE_UNIT_DIRECTORY")
    write_text(directory / UNIT, unit_text())
    command(["systemctl", "--user", "daemon-reload"])
    command(["systemctl", "--user", "enable", "--now", UNIT])
    if not active():
        raise Failure("PRODUCTION_MAINTENANCE_START_UNCONFIRMED")
    print("PRODUCTION_MAINTENANCE_INSTALLED")


def stop():
    command(["systemctl", "--user", "stop", UNIT], timeout=210)
    if active():
        raise Failure("PRODUCTION_MAINTENANCE_STOP_UNCONFIRMED")
    print("PRODUCTION_MAINTENANCE_STOPPED")


def main():
    try:
        operator()
        if len(sys.argv) < 2:
            raise Failure("PRODUCTION_MAINTENANCE_OPERATION_REQUIRED")
        operation = sys.argv[1]
        if operation == "register" and len(sys.argv) == 3:
            register(sys.argv[2])
        elif len(sys.argv) != 2:
            raise Failure("PRODUCTION_MAINTENANCE_OPERATION_INVALID")
        elif operation in ("once", "watch", "prepare", "install", "stop"):
            {"once": cycle, "watch": watch, "prepare": prepare, "install": install, "stop": stop}[operation]()
        else:
            raise Failure("PRODUCTION_MAINTENANCE_OPERATION_INVALID")
        return 0
    except Exception as failure:
        print(str(failure) if isinstance(failure, Failure) else "PRODUCTION_MAINTENANCE_FAILED", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
