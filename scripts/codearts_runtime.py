"""生产固定入口的凭据加载、实际容器和只读数据观察适配器。"""
from contextlib import contextmanager
import fcntl
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
from codearts_ssh import SOURCE, CREDENTIAL, credentials, safe_path
from codearts_pipeline import runtime_record
from release_artifact import GitHub, PREFIX
from release_manifest import SERVICES, SOURCE_URL, ReleaseError, refresh, validate_image

PORTS = {"m1-seat": 38081, "m2-room": 38082, "m3-ticket": 38083,
         "d-identity": 38084, "d-space": 38085, "d-notify": 38086}
DATABASES = {s: "db_" + {"m1-seat": "m1", "m2-room": "m2", "m3-ticket": "m3"}.get(
    s, s.replace("-", "_")) + "_prod" for s in PORTS}


def run(args, root=SOURCE, env=None, timeout=120):
    try:
        p = subprocess.run(args, cwd=root, env=env, capture_output=True, text=True, timeout=timeout)
        if p.returncode:
            raise ReleaseError("CODEARTS_RUNTIME_COMMAND_FAILED")
        return p.stdout
    except (OSError, subprocess.TimeoutExpired):
        raise ReleaseError("CODEARTS_RUNTIME_COMMAND_FAILED") from None


def context():
    root = safe_path(SOURCE)
    env = {key: os.environ[key] for key in
           ("HOME", "PATH", "LANG", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS") if key in os.environ}
    if (not root.is_dir() or run(["git", "remote", "get-url", "origin"], root, env).strip()
            not in (SOURCE_URL, SOURCE_URL + ".git")):
        raise ReleaseError("WRONG_RELEASE_REPOSITORY")
    if run(["git", "status", "--porcelain", "--untracked-files=all"], root, env).strip():
        raise ReleaseError("DIRTY_RELEASE_SOURCE")
    data = credentials(CREDENTIAL)
    env.update(GH_TOKEN=data["token"], GIT_TERMINAL_PROMPT="0", TMPDIR="/var/tmp",
               GIT_CONFIG_COUNT="2", GIT_CONFIG_KEY_0="credential.helper", GIT_CONFIG_VALUE_0="",
               GIT_CONFIG_KEY_1="credential.https://github.com.helper",
               GIT_CONFIG_VALUE_1='!f() { echo username=x-access-token; echo password="$GH_TOKEN"; }; f',
               CLOUD="1", CLOUD_STATE_DIR="/var/lib/csp",
               CLOUD_ENV_FILE="/var/lib/csp/prod/cloud.env",
               CLOUD_TOKEN_ENV_FILE="/var/lib/csp/prod/tokens.env",
               IDENTITY_KEY_DIRECTORY="/var/lib/csp/prod/rsa",
               IDENTITY_RECEIPT_KEY_DIRECTORY="/var/lib/csp/prod/receipts",
               RELEASE_REGISTRY_USER=data["username"])
    if data.get("keyProbeImage"):
        if not re.fullmatch(r"sha256:[0-9a-f]{64}", data["keyProbeImage"]):
            raise ReleaseError("INVALID_CODEARTS_KEY_PROBE_IMAGE")
        env["CLOUD_KEY_PROBE_IMAGE"] = data["keyProbeImage"]
    return root, env


@contextmanager
def session(version=None):
    root, env = context()
    descriptor = os.open(root.parent / ".codearts-source.lock", os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "r+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        # 预检也会更新共享源码；先保护仍绑定旧版本的维护任务。
        maintenance_stopped()
        run(["git", "fetch", "--no-tags", "origin", "refs/heads/main:refs/remotes/origin/main"], root, env)
        run(["git", "checkout", "--detach", "refs/remotes/origin/main"], root, env)
        previous = dict(os.environ)
        try:
            os.environ.clear()
            os.environ.update(env)
            if version:
                refresh(root, version)
            yield root, env
        finally:
            os.environ.clear()
            os.environ.update(previous)


def get(port, path):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request("GET", path)
        response = connection.getresponse()
        body = response.read(65537)
        if response.status != 200 or len(body) > 65536:
            raise ReleaseError("CODEARTS_BACKEND_UNAVAILABLE")
        return json.loads(body)
    except (OSError, ValueError, http.client.HTTPException):
        raise ReleaseError("CODEARTS_BACKEND_UNAVAILABLE") from None
    finally:
        connection.close()


def backend(service, port, manifest):
    if get(port, "/actuator/health").get("status") != "UP":
        raise ReleaseError("CODEARTS_BACKEND_UNAVAILABLE")
    data = get(port, "/actuator/info")
    if (data.get("service") != service or data.get("git", {}).get("commit", {}).get("id") != manifest["commit"]
            or not isinstance(data.get("build", {}).get("version"), str)
            or not data["build"]["version"].strip()):
        raise ReleaseError("CODEARTS_RUNNING_VERSION_MISMATCH")


def web(port):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        connection.request("GET", "/healthz")
        response = connection.getresponse()
        if response.status != 200 or response.read(256).strip() != b"ok":
            raise ReleaseError("CODEARTS_WEB_UNAVAILABLE")
    except (OSError, http.client.HTTPException):
        raise ReleaseError("CODEARTS_WEB_UNAVAILABLE") from None
    finally:
        connection.close()


def rows_sql(table):
    if not isinstance(table, str) or not re.fullmatch(r"[a-z][a-z0-9_]{0,62}", table):
        raise ReleaseError("CODEARTS_DATABASE_IDENTIFIER_INVALID")
    return ('BEGIN READ ONLY; SELECT COALESCE(json_agg(id::text ORDER BY id), \'[]\'::json) FROM public."'
            + table + '"; COMMIT;')


def database_rows(container, root):
    tables_sql = ("BEGIN READ ONLY; SELECT table_name FROM information_schema.columns "
                  "WHERE table_schema='public' AND column_name='id' ORDER BY table_name; COMMIT;")
    result = {}
    for service, database in DATABASES.items():
        command = ["docker", "exec", container, "sh", "-c",
                   'exec psql -U "$POSTGRES_USER" -d "$1" -qAt -v ON_ERROR_STOP=1 -c "$2"',
                   "csp-read-only", database]
        tables = run(command + [tables_sql], root).strip().splitlines()
        if not tables:
            raise ReleaseError("CODEARTS_PRODUCTION_DATABASE_INCOMPLETE")
        result[service] = {}
        for table in tables:
            ids = json.loads(run(command + [rows_sql(table)], root))
            if not isinstance(ids, list) or any(not isinstance(i, str) for i in ids):
                raise ReleaseError("CODEARTS_DATABASE_SNAPSHOT_INVALID")
            result[service][table] = ids
    return result


def checked(items, manifest, rows):
    if not items:
        return None
    mapped = {}
    for item in items:
        labels = item["Config"].get("Labels") or {}
        service = labels.get("com.docker.compose.service")
        if (labels.get("com.docker.compose.project") != "csp-prod" or service in mapped
                or service not in (*SERVICES, "postgres")):
            raise ReleaseError("CODEARTS_PRODUCTION_CONTAINERS_INVALID")
        if not item["State"].get("Running") or item["State"].get("Health", {}).get("Status") != "healthy":
            raise ReleaseError("CODEARTS_PRODUCTION_UNHEALTHY")
        mapped[service] = item
    if manifest is None or set(mapped) != set(SERVICES) | {"postgres"}:
        raise ReleaseError("CODEARTS_PRODUCTION_DEPLOYMENT_INCOMPLETE")
    if any(mapped[s]["Config"].get("Image") != manifest["images"][s] for s in SERVICES):
        raise ReleaseError("CODEARTS_RUNNING_IMAGE_MISMATCH")
    mounts = [m for m in mapped["postgres"]["Mounts"] if m["Destination"] == "/var/lib/postgresql/data"]
    if len(mounts) != 1 or mounts[0].get("Type") != "volume" or mounts[0].get("Name") != "csp-prod-pgdata":
        raise ReleaseError("CODEARTS_PRODUCTION_VOLUME_MISMATCH")
    if set(rows) != set(PORTS):
        raise ReleaseError("CODEARTS_PRODUCTION_DATABASE_INCOMPLETE")
    return runtime_record(manifest, mounts[0]["Name"], rows)


def image_manifest(items, metadata, run_id):
    labels = metadata["d-identity"]["Config"]["Labels"]
    manifest = {"schemaVersion": 1, "repository": "fdu-sspm-2026-group3/campus-resource-platform",
                "version": labels["org.opencontainers.image.version"],
                "commit": labels["org.opencontainers.image.revision"], "runId": run_id,
                "images": {}}
    for s in SERVICES:
        matching = [i for i in items if i["Config"]["Labels"]["com.docker.compose.service"] == s]
        if len(matching) != 1:
            raise ReleaseError("CODEARTS_PRODUCTION_CONTAINERS_INVALID")
        manifest["images"][s] = matching[0]["Config"]["Image"]
        validate_image(manifest, s, metadata[s])
    return manifest


def observe(root):
    ids = run(["docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=csp-prod"], root).split()
    if not ids:
        return None
    items = json.loads(run(["docker", "inspect", *ids], root))
    metadata = {}
    for item in items:
        service = (item["Config"].get("Labels") or {}).get("com.docker.compose.service")
        if service in SERVICES:
            metadata[service] = json.loads(run(["docker", "image", "inspect", item["Image"]], root))[0]
    if set(metadata) != set(SERVICES):
        raise ReleaseError("CODEARTS_PRODUCTION_DEPLOYMENT_INCOMPLETE")
    version = metadata["d-identity"]["Config"]["Labels"]["org.opencontainers.image.version"]
    refresh(root, version)
    from release_history import resolve
    manifest = resolve(root, version)
    if image_manifest(items, metadata, manifest["runId"]) != manifest:
        raise ReleaseError("CODEARTS_RUNNING_IMAGE_MISMATCH")
    for service, port in PORTS.items():
        backend(service, port, manifest)
    web(38080)
    pg = [i["Id"] for i in items if i["Config"]["Labels"].get("com.docker.compose.service") == "postgres"]
    if len(pg) != 1:
        raise ReleaseError("CODEARTS_PRODUCTION_CONTAINERS_INVALID")
    return checked(items, manifest, database_rows(pg[0], root))


def deployed(command, root, pipeline_run):
    from codearts_ssh import parse, apply
    maintenance_stopped()
    operation, version, ci, digest = parse(command)
    apply(operation, version, ci, digest, root, credentials(CREDENTIAL), pipeline_run=pipeline_run)


def maintenance_stopped():
    """维护只能处理登记的原版本，发布前必须显式停止。"""
    try:
        result = subprocess.run(
            ["systemctl", "--user", "is-active", "csp-production-token-maintenance.service"],
            capture_output=True, text=True, timeout=10)
        if result.returncode not in (3, 4) or result.stdout.strip() not in ("inactive", "failed", "unknown"):
            raise ReleaseError("CODEARTS_PRODUCTION_MAINTENANCE_STOP_REQUIRED")
    except (OSError, subprocess.SubprocessError):
        raise ReleaseError("CODEARTS_PRODUCTION_MAINTENANCE_STATUS_FAILED") from None
