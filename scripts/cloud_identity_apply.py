"""Test-only runtime snapshot application; no source builds, registry pulls or secret echoes."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from cloud_config import APPS, Failure, outside_checkout
from cloud_lock import deployment_lock
from identity_credentials import ENV_NAMES
from identity_secret_files import path_checked, read_environment

PROJECT = "csp-test"
NETWORK = PROJECT + "_csp"
SUBJECTS = {"m1-seat": ("M1_M2_SERVICE_SUBJECT", "M1_M3_SERVICE_SUBJECT"),
            "m3-ticket": ("M3_SUPERVISOR_USER_ID",)}


def command(args, child, timeout=30):
    try:
        result = subprocess.run(args, env=child, capture_output=True, text=True, timeout=timeout)
        if result.returncode:
            raise Failure("CLOUD_IDENTITY_COMMAND_FAILED")
        return result.stdout
    except (OSError, subprocess.SubprocessError):
        raise Failure("CLOUD_IDENTITY_COMMAND_FAILED") from None


def environment(item):
    values = {}
    for line in item["Config"]["Env"]:
        key, separator, value = line.partition("=")
        if not separator or key in values:
            raise Failure("INVALID_RUNNING_ENVIRONMENT")
        values[key] = value
    return values


def running(child, commit):
    ids = command(["docker", "ps", "-q", "--filter", "label=com.docker.compose.project=" + PROJECT], child).split()
    if len(ids) != 8 or any(not re.fullmatch(r"[a-f0-9]{12,64}", value) for value in ids):
        raise Failure("CLOUD_RUNNING_STACK_MISMATCH")
    items = json.loads(command(["docker", "inspect", *ids], child))
    selected = {}
    for item in items:
        labels = item["Config"]["Labels"]
        name = labels.get("com.docker.compose.service")
        if (labels.get("com.docker.compose.project") != PROJECT or name in selected
                or name not in (*APPS, "postgres", "web")
                or not item["State"].get("Running") or item["State"].get("Health", {}).get("Status") != "healthy"):
            raise Failure("CLOUD_RUNNING_STACK_MISMATCH")
        if set(item["NetworkSettings"]["Networks"]) != {NETWORK}:
            raise Failure("CLOUD_RUNNING_NETWORK_MISMATCH")
        target, published = (80, 28080) if name == "web" else (5432, 25432) if name == "postgres" else (
            8080, {"m1-seat": 28081, "m2-room": 28082, "m3-ticket": 28083,
                   "d-identity": 28084, "d-space": 28085, "d-notify": 28086}[name])
        if item["HostConfig"].get("PortBindings") != {
                str(target) + "/tcp": [{"HostIp": "127.0.0.1", "HostPort": str(published)}]}:
            raise Failure("CLOUD_RUNNING_PORT_MISMATCH")
        if name in APPS:
            values = environment(item)
            if values.get("GIT_COMMIT_ID") != commit or values.get("SPRING_PROFILES_ACTIVE") != "test":
                raise Failure("CLOUD_RUNNING_COMMIT_MISMATCH")
            info = json.loads(command(["docker", "exec", item["Id"], "curl", "-fsS", "--max-time", "5",
                                       "http://127.0.0.1:8080/actuator/info"], child))
            if (info.get("service") != name or info.get("git", {}).get("commit", {}).get("id") != commit
                    or not info.get("build", {}).get("version")):
                raise Failure("CLOUD_RUNNING_COMMIT_MISMATCH")
        selected[name] = item
    if set(selected) != {*APPS, "postgres", "web"}:
        raise Failure("CLOUD_RUNNING_STACK_MISMATCH")
    return selected


def snapshot(item, service):
    config, host = item["Config"], item["HostConfig"]
    unsupported = ("Privileged", "CapAdd", "CapDrop", "Devices", "DeviceRequests", "ExtraHosts",
                   "Dns", "DnsSearch", "DnsOptions", "Tmpfs", "SecurityOpt", "VolumesFrom", "UsernsMode",
                   "CpusetCpus", "CpusetMems", "CpuShares", "CpuPeriod", "CpuQuota", "MemoryReservation",
                   "MemorySwappiness", "OomKillDisable", "Ulimits", "Links", "GroupAdd")
    if any(host.get(key) for key in unsupported) or config.get("Tty") or config.get("OpenStdin"):
        raise Failure("UNSUPPORTED_RUNNING_CONFIGURATION")
    if (host.get("Memory", 0) <= 0 or host.get("NanoCpus", 0) <= 0 or host.get("PidsLimit", 0) <= 0
            or host.get("LogConfig") != {"Type": "json-file", "Config": {"max-size": "10m", "max-file": "3"}}):
        raise Failure("UNSAFE_RUNNING_RESOURCES")
    network = item["NetworkSettings"]["Networks"][NETWORK]
    if network.get("IPAMConfig"):
        raise Failure("UNSUPPORTED_RUNNING_CONFIGURATION")
    model = {"image": item["Image"], "pull_policy": "never", "environment": environment(item),
             "entrypoint": config.get("Entrypoint") or [], "command": config.get("Cmd") or [],
             "user": config["User"], "working_dir": config["WorkingDir"],
             "mem_limit": host["Memory"], "cpus": host["NanoCpus"] / 1_000_000_000,
             "pids_limit": host["PidsLimit"], "shm_size": host["ShmSize"],
             "read_only": bool(host.get("ReadonlyRootfs")), "init": bool(host.get("Init")),
             "restart": host["RestartPolicy"]["Name"],
             "logging": {"driver": "json-file", "options": host["LogConfig"]["Config"]},
             "networks": {"csp": {"aliases": [service]}},
             "ports": [{"target": 8080, "published": str({
                 "m1-seat": 28081, "m2-room": 28082, "m3-ticket": 28083, "d-space": 28085}[service]),
                        "host_ip": "127.0.0.1", "protocol": "tcp"}],
             "labels": {key: value for key, value in config.get("Labels", {}).items()
                        if not key.startswith("com.docker.compose.")}}
    if host.get("MemorySwap"):
        model["memswap_limit"] = host["MemorySwap"]
    health = config["Healthcheck"]
    model["healthcheck"] = {"test": health["Test"]}
    for source, target in (("Interval", "interval"), ("Timeout", "timeout"), ("StartPeriod", "start_period"),
                           ("StartInterval", "start_interval")):
        if health.get(source):
            model["healthcheck"][target] = str(health[source]) + "ns"
    if "Retries" in health:
        model["healthcheck"]["retries"] = health["Retries"]
    # These consumers currently have no mounted state. Reject rather than alter an unknown volume model.
    if item.get("Mounts"):
        raise Failure("UNSUPPORTED_RUNNING_MOUNTS")
    return {"name": PROJECT, "services": {service: model},
            "networks": {"csp": {"external": True, "name": NETWORK}}}


def update(model, service, overlay, env_file):
    values = read_environment(overlay)
    names = ENV_NAMES[service]
    if any(name not in values for name in names) or len({values[name] for name in names}) != 1:
        raise Failure("SERVICE_TOKEN_MISMATCH")
    target = model["services"][service]["environment"]
    target.update({name: values[name] for name in names})
    if env_file:
        path = path_checked(env_file)
        if "test" not in path.parts:
            raise Failure("CLOUD_SECRET_ENVIRONMENT_MISMATCH")
        for line in path.read_text().splitlines():
            key, separator, value = line.partition("=")
            if key in SUBJECTS.get(service, ()):
                if not separator or not re.fullmatch(r"[1-9][0-9]*", value):
                    raise Failure("INVALID_CLOUD_SUBJECT")
                target[key] = value


def escaped(value):
    if isinstance(value, str):
        return value.replace("$", "$$")
    if isinstance(value, list):
        return [escaped(item) for item in value]
    if isinstance(value, dict):
        return {key: escaped(item) for key, item in value.items()}
    return value


def apply(service, commit, state, overlay, env_file=None, child=None):
    if service not in ENV_NAMES or service not in ("m1-seat", "m2-room", "m3-ticket", "d-space"):
        raise Failure("UNWIRED_CONSUMER")
    if not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", commit or ""):
        raise Failure("CLOUD_APPLY_COMMIT_REQUIRED")
    state = outside_checkout(state)
    overlay = path_checked(overlay)
    if "test" not in overlay.parts:
        raise Failure("CLOUD_SECRET_ENVIRONMENT_MISMATCH")
    child = dict(os.environ) if child is None else child
    with deployment_lock(state / "deploy.lock"):
        before = running(child, commit)
        item = before[service]
        if not re.fullmatch(r"sha256:[a-f0-9]{64}", item["Image"]):
            raise Failure("CLOUD_RUNNING_IMAGE_MISMATCH")
        network = json.loads(command(["docker", "network", "inspect", NETWORK], child))[0]
        if (network.get("Name") != NETWORK or network.get("Driver") != "bridge"
                or network.get("Labels", {}).get("com.docker.compose.project") != PROJECT):
            raise Failure("CLOUD_RUNNING_NETWORK_MISMATCH")
        image = json.loads(command(["docker", "image", "inspect", item["Image"]], child))[0]
        if image.get("Id") != item["Image"] or image.get("Os") != "linux" or image.get("Architecture") != "amd64":
            raise Failure("CLOUD_RUNNING_IMAGE_MISMATCH")
        model = snapshot(item, service)
        update(model, service, overlay, env_file)
        desired = model["services"][service]["environment"]
        if desired == environment(item):
            print("CLOUD_IDENTITY_APPLIED service=" + service + " status=unchanged commit=" + commit)
            return
        with tempfile.TemporaryDirectory(prefix=".identity-apply-", dir=state) as folder:
            path = Path(folder) / "compose.json"
            descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(descriptor, "w") as stream:
                json.dump(escaped(model), stream)
            command(["docker", "compose", "-p", PROJECT, "-f", str(path), "up", "--wait",
                     "--wait-timeout", "120", "-d", "--no-build", "--pull", "never", "--no-deps",
                     "--force-recreate", service], child, timeout=180)
        after = running(child, commit)
        if (after[service]["Image"] != item["Image"] or environment(after[service]) != desired
                or snapshot(after[service], service) != model
                or any(after[name]["Id"] != original["Id"] for name, original in before.items() if name != service)):
            raise Failure("CLOUD_IDENTITY_POSTCHECK_FAILED")
        print("CLOUD_IDENTITY_APPLIED service=" + service + " status=updated commit=" + commit)
