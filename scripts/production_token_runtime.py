"""生产维护的实际容器检查和原镜像单消费者重建。"""
import copy
import json
import os
from pathlib import Path
import re
import subprocess
from cloud_identity_apply import environment, escaped
from codearts_runtime import PORTS, backend, web
from identity_secret_files import Failure, write_text
from release_manifest import SERVICES, validate_image

PROJECT, NETWORK = "csp-prod", "csp-prod_csp"


def command(args, timeout=30):
    # 不继承应用或仓库读取凭据；Docker连接位置由维护用户环境提供。
    child = {key: value for key, value in os.environ.items()
             if key in ("PATH", "HOME", "DOCKER_HOST", "DOCKER_CONTEXT", "XDG_RUNTIME_DIR")}
    try:
        result = subprocess.run(args, env=child, capture_output=True, text=True, timeout=timeout)
        if result.returncode:
            raise Failure("PRODUCTION_MAINTENANCE_COMMAND_FAILED")
        return result.stdout
    except (OSError, subprocess.SubprocessError):
        raise Failure("PRODUCTION_MAINTENANCE_COMMAND_FAILED") from None


def snapshot(item, service, project=PROJECT, network=NETWORK, ports=None):
    config, host = item["Config"], item["HostConfig"]
    unsupported = ("Privileged", "CapAdd", "CapDrop", "Devices", "DeviceRequests", "ExtraHosts",
                   "Dns", "DnsSearch", "DnsOptions", "Tmpfs", "SecurityOpt", "VolumesFrom", "UsernsMode",
                   "CpusetCpus", "CpusetMems", "CpuShares", "CpuPeriod", "CpuQuota", "MemoryReservation",
                   "MemorySwappiness", "OomKillDisable", "Ulimits", "Links", "GroupAdd")
    if (any(host.get(key) for key in unsupported) or config.get("Tty") or config.get("OpenStdin")
            or item.get("Mounts") or item["NetworkSettings"]["Networks"][network].get("IPAMConfig")):
        raise Failure("PRODUCTION_MAINTENANCE_UNSUPPORTED_CONFIGURATION")
    if (host.get("Memory", 0) <= 0 or host.get("NanoCpus", 0) <= 0 or host.get("PidsLimit", 0) <= 0
            or host.get("LogConfig") != {"Type": "json-file", "Config": {"max-size": "10m", "max-file": "3"}}):
        raise Failure("PRODUCTION_MAINTENANCE_UNSAFE_RESOURCES")
    if ports is None:
        ports = [{"target": 8080, "published": str(PORTS[service]),
                  "host_ip": "127.0.0.1", "protocol": "tcp"}]
    model = {"image": config["Image"], "pull_policy": "never", "environment": environment(item),
             "entrypoint": config.get("Entrypoint") or [], "command": config.get("Cmd") or [],
             "user": config["User"], "working_dir": config["WorkingDir"],
             "mem_limit": host["Memory"], "cpus": host["NanoCpus"] / 1_000_000_000,
             "pids_limit": host["PidsLimit"], "shm_size": host["ShmSize"],
             "read_only": bool(host.get("ReadonlyRootfs")), "init": bool(host.get("Init")),
             "restart": host["RestartPolicy"]["Name"], "ports": copy.deepcopy(ports),
             "logging": {"driver": "json-file", "options": host["LogConfig"]["Config"]},
             "networks": {"csp": {"aliases": [service]}},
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
    return {"name": project, "services": {service: model},
            "networks": {"csp": {"external": True, "name": network}}}


def running(manifest):
    ids = command(["docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + PROJECT]).split()
    if len(ids) != 8 or any(not re.fullmatch(r"[a-f0-9]{12,64}", i) for i in ids):
        raise Failure("PRODUCTION_MAINTENANCE_STACK_MISMATCH")
    items = json.loads(command(["docker", "inspect", *ids]))
    result = {}
    for item in items:
        labels = item["Config"].get("Labels") or {}
        service = labels.get("com.docker.compose.service")
        if (labels.get("com.docker.compose.project") != PROJECT or service in result
                or service not in (*SERVICES, "postgres")
                or not item["State"].get("Running")
                or item["State"].get("Health", {}).get("Status") != "healthy"
                or set(item["NetworkSettings"]["Networks"]) != {NETWORK}):
            raise Failure("PRODUCTION_MAINTENANCE_STACK_MISMATCH")
        port, target = ((38080, 80) if service == "web" else (35432, 5432) if service == "postgres"
                        else (PORTS[service], 8080))
        if item["HostConfig"].get("PortBindings") != {
                str(target) + "/tcp": [{"HostIp": "0.0.0.0" if service == "web" else "127.0.0.1",
                                       "HostPort": str(port)}]}:
            raise Failure("PRODUCTION_MAINTENANCE_PORT_MISMATCH")
        if service in SERVICES:
            if item["Config"]["Image"] != manifest["images"][service]:
                raise Failure("PRODUCTION_MAINTENANCE_IMAGE_MISMATCH")
            metadata = json.loads(command(["docker", "image", "inspect", item["Image"]]))[0]
            validate_image(manifest, service, metadata)
            if metadata.get("Id") != item["Image"] or metadata.get("Os") != "linux" or metadata.get("Architecture") != "amd64":
                raise Failure("PRODUCTION_MAINTENANCE_IMAGE_MISMATCH")
        if service in PORTS:
            values = environment(item)
            if values.get("SPRING_PROFILES_ACTIVE") != "prod" or values.get("GIT_COMMIT_ID") != manifest["commit"]:
                raise Failure("PRODUCTION_MAINTENANCE_COMMIT_MISMATCH")
            backend(service, port, manifest)
        if service == "postgres":
            mounts = [m for m in item.get("Mounts", []) if m["Destination"] == "/var/lib/postgresql/data"]
            if len(mounts) != 1 or mounts[0].get("Name") != "csp-prod-pgdata" or mounts[0].get("Type") != "volume":
                raise Failure("PRODUCTION_MAINTENANCE_VOLUME_MISMATCH")
        result[service] = item
    if set(result) != set(SERVICES) | {"postgres"}:
        raise Failure("PRODUCTION_MAINTENANCE_STACK_MISMATCH")
    network = json.loads(command(["docker", "network", "inspect", NETWORK]))[0]
    if (network.get("Name") != NETWORK or network.get("Driver") != "bridge"
            or network.get("Labels", {}).get("com.docker.compose.project") != PROJECT):
        raise Failure("PRODUCTION_MAINTENANCE_NETWORK_MISMATCH")
    web(38080)
    return result


def rebuild(model, service, path):
    write_text(Path(path), json.dumps(escaped(model)))
    command(["docker", "compose", "-p", model["name"], "-f", str(path), "up", "--wait",
             "--wait-timeout", "120", "-d", "--no-build", "--pull", "never", "--no-deps",
             "--force-recreate", service], timeout=180)
