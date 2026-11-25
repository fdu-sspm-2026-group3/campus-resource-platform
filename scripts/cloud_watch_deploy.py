"""Only explicitly registered test watches participate in a cloud deployment."""
from contextlib import contextmanager
import importlib.util
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
from cloud_config import Failure, outside_checkout
from cloud_identity_apply import running
from cloud_lock import deployment_lock
from identity_secret_files import path_checked, read_json, write_json, write_text

SERVICES = {"m1-seat", "m2-room", "m3-ticket", "d-space"}
ROOT = Path(__file__).resolve().parents[1]


def systemctl(operation, unit, property_name=None):
    arguments = ["systemctl", "--user", operation, unit]
    if property_name:
        arguments += ["--property=" + property_name, "--value"]
    try:
        result = subprocess.run(arguments, capture_output=True, text=True, timeout=30)
        if result.returncode:
            raise Failure("CLOUD_WATCH_UNIT_OPERATION_FAILED")
        return result.stdout.strip()
    except (OSError, subprocess.SubprocessError):
        raise Failure("CLOUD_WATCH_UNIT_OPERATION_FAILED") from None


def watch_config(path):
    spec = importlib.util.spec_from_file_location("csp_watch_config", ROOT / "scripts/cloud-identity-watch.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.configuration(path)[1]


class WatchDeployment:
    def __init__(self, state, registration):
        self.state = state
        self.manifest = path_checked(registration)
        self.private = state / "test"
        if not self.manifest.is_relative_to(self.private):
            raise Failure("CLOUD_WATCH_REGISTRATION_OUTSIDE_STATE")
        data = read_json(self.manifest)
        self.manifest_raw = self.manifest.read_bytes()
        if set(data) != {"project", "configs"} or data["project"] != "csp-test":
            raise Failure("INVALID_CLOUD_WATCH_REGISTRATION")
        if not isinstance(data["configs"], dict) or set(data["configs"]) != SERVICES:
            raise Failure("INVALID_CLOUD_WATCH_REGISTRATION")
        self.records, self.stopped, self.updated = [], [], False
        commits = set()
        for service, value in sorted(data["configs"].items()):
            path = path_checked(value)
            if not path.is_relative_to(self.private):
                raise Failure("CLOUD_WATCH_CONFIG_OUTSIDE_STATE")
            config = watch_config(path)
            if (config["environment"] != "test" or config["service"] != service
                    or not config.get("apply") or config.get("apply_mode") != "cloud-test"
                    or config["state_dir"] != str(state) or config.get("cycles", 0) != 0):
                raise Failure("CLOUD_WATCH_CONFIG_MISMATCH")
            for key in ("credentials_file", "token_file", "token_env_file", "env_file"):
                if key in config and not Path(config[key]).is_relative_to(self.private):
                    raise Failure("CLOUD_WATCH_CONFIG_OUTSIDE_STATE")
            commits.add(config["apply_commit"])
            self.records.append({"path": path, "config": config, "raw": path.read_bytes(),
                                 "unit": "csp-identity-watch-test-" + service + ".service"})
        if len(commits) != 1 or len({record["path"] for record in self.records}) != 4:
            raise Failure("CLOUD_WATCH_COMMIT_MISMATCH")
        self.old_commit = commits.pop()

    def unchanged(self):
        path_checked(self.manifest)
        if self.manifest.read_bytes() != self.manifest_raw:
            raise Failure("CLOUD_WATCH_REGISTRATION_CHANGED")
        for record in self.records:
            path_checked(record["path"])
            if record["path"].read_bytes() != record["raw"]:
                raise Failure("CLOUD_WATCH_CONFIG_CHANGED")

    def before(self):
        self.unchanged()
        running(dict(os.environ), self.old_commit)

    def stop(self):
        # Validate all installed units before stopping any. No unit installation or arbitrary config edits.
        for record in self.records:
            unit = record["unit"]
            expected = Path.home() / ".config/systemd/user" / unit
            fragment = systemctl("show", unit, "FragmentPath")
            if fragment != str(expected) or expected.is_symlink():
                raise Failure("CLOUD_WATCH_UNIT_MISMATCH")
            for parent in (expected.parent, expected.parent.parent, expected.parent.parent.parent, Path.home()):
                info = parent.stat()
                if parent.is_symlink() or info.st_uid != os.getuid() or info.st_mode & 0o022:
                    raise Failure("CLOUD_WATCH_UNIT_MISMATCH")
            info = expected.stat()
            if not expected.is_file() or info.st_uid != os.getuid() or info.st_mode & 0o077:
                raise Failure("CLOUD_WATCH_UNIT_MISMATCH")
            commands = [line[len("ExecStart="):] for line in expected.read_text().splitlines()
                        if line.startswith("ExecStart=")]
            if len(commands) != 1:
                raise Failure("CLOUD_WATCH_UNIT_MISMATCH")
            parts = shlex.split(commands[0])
            if (len(parts) != 6 or not Path(parts[0]).is_absolute() or parts[1] != "-B"
                    or not parts[2].endswith("/scripts/cloud-identity-watch.py")
                    or parts[3:] != ["run", "--config", str(record["path"])]):
                raise Failure("CLOUD_WATCH_UNIT_MISMATCH")
        self.unchanged()
        for record in self.records:
            systemctl("stop", record["unit"])
            self.stopped.append(record["unit"])
            if systemctl("show", record["unit"], "ActiveState") != "inactive":
                raise Failure("CLOUD_WATCH_STOP_FAILED")
        print("CLOUD_WATCH_DEPLOY status=stopped count=4", flush=True)

    def success(self, commit):
        if not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", commit):
            raise Failure("CLOUD_WATCH_COMMIT_REQUIRED")
        running(dict(os.environ), commit)
        self.unchanged()
        # Each file replace is atomic; all watchers remain stopped throughout the multi-file update.
        written = []
        try:
            for record in self.records:
                config = dict(record["config"], apply_commit=commit)
                write_json(record["path"], config)
                written.append(record)
        except (Failure, OSError):
            for record in written:
                if read_json(record["path"]) == dict(record["config"], apply_commit=commit):
                    write_text(record["path"], record["raw"].decode())
            raise
        for record in self.records:
            record["raw"] = record["path"].read_bytes()
        self.new_commit = commit
        self.updated = True
        print("CLOUD_WATCH_DEPLOY status=commit-updated count=4 commit=" + commit, flush=True)

    def restore(self):
        if not self.stopped:
            return
        try:
            with deployment_lock(self.state / "deploy.lock"):
                self.unchanged()
                running(dict(os.environ), self.new_commit if self.updated else self.old_commit)
                for unit in self.stopped:
                    systemctl("reset-failed", unit)
                    systemctl("restart", unit)
        except (Failure, OSError, ValueError, KeyError, TypeError):
            for unit in self.stopped:
                try:
                    systemctl("stop", unit)
                except Failure:
                    pass
            print("CLOUD_WATCH_DEPLOY status=held-stopped reason=stack-unverified", flush=True)
            if self.updated:
                raise Failure("CLOUD_WATCH_RESTART_FAILED") from None
            return
        print("CLOUD_WATCH_DEPLOY status=restarted apply=pending count=" + str(len(self.stopped)), flush=True)


@contextmanager
def watch_deployment(state):
    registration = os.getenv("CLOUD_WATCH_DEPLOY_FILE")
    if not registration:
        yield None
        return
    if os.getuid() == 0:
        raise Failure("CLOUD_WATCH_NONROOT_REQUIRED")
    state = outside_checkout(state)
    # Separate lock prevents a second deploy from restarting/stopping units while this hook is active.
    with deployment_lock(state / "watch-deploy.lock"):
        hook = WatchDeployment(state, registration)
        try:
            hook.stop()
            yield hook
        finally:
            hook.restore()
