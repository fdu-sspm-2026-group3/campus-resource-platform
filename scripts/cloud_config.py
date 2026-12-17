"""读取云端秘密文件，并验证镜像来源及实际 Compose 隔离。"""
import ipaddress
import json
import os
from pathlib import Path
import re
import stat
import subprocess
from urllib.parse import urlsplit
from identity_secret_files import Failure

ROOT = Path(__file__).resolve().parents[1]
APPS = ("d-identity", "d-space", "d-notify", "m1-seat", "m2-room", "m3-ticket")
TOKENS = {"D_IDENTITY_AUDIT_TOKEN", "D_SPACE_AUDIT_TOKEN", "M1_CHECKIN_CONFIG_TOKEN",
          "D_NOTIFY_M1_TOKEN", "M2_SERVICE_TOKEN", "M3_SERVICE_TOKEN", "D_NOTIFY_M3_TOKEN",
          "M3_IDENTITY_SERVICE_TOKEN"}
PORTS = {"postgres": 5432, "web": 8080, "d-identity": 8084, "d-space": 8085,
         "d-notify": 8086, "m1-seat": 8081, "m2-room": 8082, "m3-ticket": 8083}


def outside_checkout(path):
    path = Path(os.path.abspath(path))
    for part in (path, *path.parents):
        if part.is_symlink() or (part / ".git").exists():
            raise Failure("UNSAFE_CLOUD_PATH")
    return path


def secret_file(path, owner=None):
    path = outside_checkout(path)
    info = path.stat()
    owner = os.getuid() if owner is None else owner
    if (not stat.S_ISREG(info.st_mode) or info.st_uid != owner
            or stat.S_IMODE(info.st_mode) not in (0o600, 0o400)
            or stat.S_IMODE(path.parent.stat().st_mode) != 0o700
            or path.parent.stat().st_uid != owner or info.st_size > 65536):
        raise Failure("UNSAFE_CLOUD_SECRET_FILE")
    return path.resolve()


def env_values(path):
    values = {}
    for line in path.read_text().splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, separator, value = line.partition("=")
        if not separator or not re.fullmatch(r"[A-Z][A-Z0-9_]*", key) or key in values:
            raise Failure("INVALID_CLOUD_ENV_FILE")
        # 保留单行字面值，物化 Compose 配置时再转义插值字符。
        if any(character in value for character in ("\x00", "\r", "\n")):
            raise Failure("INVALID_CLOUD_ENV_FILE")
        values[key] = value
    return values


def image_checked(image, registries):
    if not isinstance(image, str) or not re.fullmatch(
            r"[a-z0-9.-]+(?::[0-9]+)?/[a-z0-9_./-]+(?::[A-Za-z0-9_.-]+|@sha256:[a-f0-9]{64})", image):
        raise Failure("UNTRUSTED_CLOUD_IMAGE")
    if image.split("/", 1)[0] not in registries or image.endswith(":latest"):
        raise Failure("UNTRUSTED_CLOUD_IMAGE")
    return image


def web_binding(value):
    bind = value or ".".join(("127", "0", "0", "1"))
    try:
        ipaddress.IPv4Address(bind)
    except ValueError:
        raise Failure("INVALID_CLOUD_WEB_BIND") from None
    return bind


def m1_endpoint_checked(value):
    if value == "":
        return  # 空值沿用 Compose 中的 m1-seat 默认地址。
    try:
        if not isinstance(value, str) or re.search(r"[\s\\?#\x00-\x1f]", value):
            raise ValueError()
        parsed = urlsplit(value)
        host, port = parsed.hostname, parsed.port
        if (parsed.scheme not in ("http", "https") or not host
                or parsed.username is not None or parsed.password is not None
                or parsed.netloc.endswith(":") or port is not None and not 1 <= port <= 65535
                or parsed.path not in ("/api/m1/v1", "/api/m1/v1/")):
            raise ValueError()
        try:
            address = ipaddress.ip_address(host)
            internal = address.is_loopback or address.version == 4 and any(
                address in ipaddress.ip_network(network) for network in (
                    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))
        except ValueError:
            internal = host in ("localhost", "m1-seat")
        if parsed.scheme == "http" and not internal:
            raise ValueError()
    except (ValueError, TypeError):
        raise Failure("INVALID_CLOUD_M1_ENDPOINT") from None


def values_checked(values):
    allowed = {"POSTGRES_USER", "POSTGRES_PASSWORD", "POSTGRES_IMAGE", "MAVEN_IMAGE", "JRE_IMAGE",
               "NODE_IMAGE", "NGINX_IMAGE", "CLOUD_TRUSTED_REGISTRIES", "CLOUD_WEB_BIND",
               "M1_M2_SERVICE_SUBJECT", "M1_M3_SERVICE_SUBJECT", "M1_CHECKIN_DEVICE_HASHES",
               "M3_SUPERVISOR_USER_ID", "M2_DEMO_ROOM_ID", "M3_ESCALATION_DISPATCH_TIMEOUT",
               "M3_ESCALATION_REPAIR_TIMEOUT", "M1_CHECKIN_POLL_MS", "M1_REMINDER_POLL_MS",
               "M1_CHECKIN_SCHEDULING_ENABLED", "M1_REMINDER_SCHEDULING_ENABLED",
               "M2_OUTBOX_SCHEDULING_ENABLED", "M2_OUTBOX_POLL_MS", "D_SPACE_AUDIT_POLL_MS",
               "M2_WORKFLOW_SCHEDULING_ENABLED", "M2_WORKFLOW_POLL_MS", "M2_LEGACY_TIMEOUT_MINUTES",
               "SMTP_HOST", "SMTP_PORT", "SMTP_FROM", "SMTP_USERNAME", "SMTP_PASSWORD", "SMTP_STARTTLS",
               "M1_BASE_URL"}
    if set(values) - allowed:
        raise Failure("INVALID_CLOUD_ENV_FILE")
    if "M1_BASE_URL" in values:
        m1_endpoint_checked(values["M1_BASE_URL"])


def offline_values(environment, registries, context_output=None):
    raw = os.getenv("CLOUD_OFFLINE_ENV_FILE")
    if not raw:
        return {}
    if environment != "test" or os.getenv("CLOUD_OFFLINE_TEST") != "yes":
        raise Failure("OFFLINE_TEST_ONLY")
    path = secret_file(raw)
    if "test" not in path.parts:
        raise Failure("OFFLINE_TEST_ONLY")
    values = env_values(path)
    allowed = {"POSTGRES_IMAGE", "MAVEN_IMAGE", "JRE_IMAGE", "NODE_IMAGE", "NGINX_IMAGE"}
    if not values or set(values) - allowed:
        raise Failure("INVALID_OFFLINE_IMAGE_FILE")
    for key, value in values.items():
        if not re.fullmatch(r"sha256:[a-f0-9]{64}", value):
            raise Failure("INVALID_OFFLINE_IMAGE_FILE")
        receipt = secret_file(path.with_name(path.name + "." + key + ".proof.json"))
        try:
            proof = json.loads(receipt.read_text())
        except ValueError:
            raise Failure("INVALID_OFFLINE_IMPORT_RECEIPT") from None
        if (proof.get("loadedImageId") != value or proof.get("platform") != "linux/amd64"
                or not re.fullmatch(r"sha256:[a-f0-9]{64}", proof.get("imageId", ""))
                or not re.fullmatch(r"[a-f0-9]{64}", proof.get("archiveSha256", ""))):
            raise Failure("OFFLINE_IMPORT_RECEIPT_MISMATCH")
        reference = image_checked(proof.get("reference"), registries)
        if not re.fullmatch(r".+@sha256:[a-f0-9]{64}", reference):
            raise Failure("OFFLINE_MANIFEST_DIGEST_REQUIRED")
        if context_output is not None and key != "POSTGRES_IMAGE":
            layout = outside_checkout(receipt.parent / proof.get("layoutDirectory", ""))
            manifest_hash = reference.split("@")[1]
            raw = layout / "blobs/sha256" / manifest_hash.split(":")[1]
            if (not layout.is_dir() or layout.stat().st_mode & 0o077 or not raw.is_file()
                    or "sha256:" + __import__("cloud_oci").file_digest(raw) != manifest_hash):
                raise Failure("OFFLINE_BUILD_LAYOUT_REQUIRED")
            context_output[key] = "oci-layout://" + str(layout) + "@" + manifest_hash
    return values


def build_contexts(model, contexts):
    for service in model["services"].values():
        build = service.get("build")
        if not build:
            continue
        for key, context in contexts.items():
            if key in build.get("args", {}):
                name = "csp-offline-" + key.lower().replace("_", "-")
                build["args"][key] = name
                build.setdefault("additional_contexts", {})[name] = context
    return model


def key_directories(environment):
    directories = []
    nonroot = os.getuid() != 0
    for variable, filename in (("IDENTITY_KEY_DIRECTORY", "signing.jwk"),
                               ("IDENTITY_RECEIPT_KEY_DIRECTORY", "mac.key")):
        raw = os.getenv(variable)
        if not raw:
            raise Failure("CLOUD_IDENTITY_DIRECTORY_REQUIRED")
        if nonroot:
            from cloud_key_probe import directory_checked
            directory = directory_checked(raw)
        else:
            directory = outside_checkout(raw)
            # root 沿用原有属主和权限位校验。
            secret_file(directory / filename, owner=10001)
        directories.append(directory)
    if directories[0] == directories[1]:
        raise Failure("CLOUD_SECRET_DIRECTORIES_MUST_BE_DISTINCT")
    # 路径必须包含环境名，避免测试和生产共用秘密。
    if any(environment not in directory.parts for directory in directories):
        raise Failure("CLOUD_SECRET_ENVIRONMENT_MISMATCH")
    if nonroot:
        from cloud_key_probe import probe
        probe(directories, environment)
    return directories


def compose_files(environment):
    return [ROOT / ("infra/compose/docker-compose." + name + ".yml") for name in (
        "base", environment, "cloud", "cloud-" + environment, "identity-key", "identity-receipt-key")]


def release_context(child):
    from release_history import CONTEXT

    for key, pattern in (
            ("RELEASE_REGISTRY_USER", r"[A-Za-z0-9][A-Za-z0-9-]{0,38}"),
            ("RELEASE_MANIFEST_SHA256", r"sha256:[0-9a-f]{64}"),
            (CONTEXT, r"[A-Za-z0-9_-]{1,128}")):
        value = os.getenv(key)
        if value:
            if not re.fullmatch(pattern, value):
                raise Failure("INVALID_CLOUD_RELEASE_CONTEXT")
            child[key] = value
    token = os.getenv("GH_TOKEN") or os.getenv("GITHUB_TOKEN")
    if token:
        # 重建限定 GitHub 的 helper，不透传可执行命令或可能外发的 extraheader。
        child.update(GH_TOKEN=token, GIT_TERMINAL_PROMPT="0", GCM_INTERACTIVE="never",
                     GIT_CONFIG_COUNT="2", GIT_CONFIG_KEY_0="credential.helper", GIT_CONFIG_VALUE_0="",
                     GIT_CONFIG_KEY_1="credential.https://github.com.helper",
                     GIT_CONFIG_VALUE_1='!f() { echo username=x-access-token; echo password="$GH_TOKEN"; }; f')


def configuration(environment):
    if environment not in ("test", "prod"):
        raise Failure("CLOUD_ENVIRONMENT_REQUIRED")
    if not os.getenv("CLOUD_ENV_FILE") or not os.getenv("CLOUD_TOKEN_ENV_FILE"):
        raise Failure("CLOUD_ENV_AND_TOKEN_FILES_REQUIRED")
    env_file = secret_file(os.environ["CLOUD_ENV_FILE"])
    token_file = secret_file(os.environ["CLOUD_TOKEN_ENV_FILE"])
    if environment not in env_file.parts or environment not in token_file.parts or env_file == token_file:
        raise Failure("CLOUD_SECRET_ENVIRONMENT_MISMATCH")
    values = env_values(env_file)
    values_checked(values)
    tokens = env_values(token_file)
    if set(tokens) - TOKENS:
        raise Failure("INVALID_CLOUD_TOKEN_FILE")
    for token in tokens.values():
        if token and not re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", token):
            raise Failure("INVALID_CLOUD_TOKEN_FILE")
    password = values.get("POSTGRES_PASSWORD", "")
    if len(password) < 24 or password.lower() in ("csp", "password"):
        raise Failure("STRONG_POSTGRES_PASSWORD_REQUIRED")
    registries = set(values.get("CLOUD_TRUSTED_REGISTRIES", "").split(","))
    if not registries or "" in registries:
        raise Failure("CLOUD_TRUSTED_REGISTRIES_REQUIRED")
    contexts = {}
    offline = offline_values(environment, registries, contexts)
    for key in ("POSTGRES_IMAGE", *(() if environment == "prod" else
                                   ("MAVEN_IMAGE", "JRE_IMAGE", "NODE_IMAGE", "NGINX_IMAGE"))):
        if key not in offline:
            image_checked(values.get(key), registries)
    values.update(offline)
    bind = web_binding(values.get("CLOUD_WEB_BIND"))
    directories = key_directories(environment)
    # 只导出经过校验的字面值，Compose 进程环境优先于 dotenv 插值。
    child = {key: value for key, value in os.environ.items() if key in (
        "PATH", "HOME", "TMPDIR", "DOCKER_HOST", "SSH_AUTH_SOCK", "GITHUB_ACTIONS", "GITHUB_ACTOR",
        "GITHUB_TOKEN", "GH_TOKEN", "RELEASE_RUN_ID", "VERSION")}
    if environment == "prod":
        release_context(child)
    child.update(values)
    child.update(tokens)
    child.update(POSTGRES_DB_SUFFIX=environment, SPRING_PROFILES_ACTIVE=environment,
                 CLOUD_WEB_BIND=bind, COMPOSE_PARALLEL_LIMIT="1",
                 IDENTITY_KEY_DIRECTORY=str(directories[0]), IDENTITY_RECEIPT_KEY_DIRECTORY=str(directories[1]))
    if offline:
        child["CLOUD_OFFLINE_TEST"] = "yes"
        child["CLOUD_OFFLINE_KEYS"] = ",".join(sorted(offline))
        child["CLOUD_OFFLINE_CONTEXTS"] = json.dumps(contexts)
    for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "LD_PRELOAD", "BASH_ENV", "PYTHONPATH",
                "COMPOSE_FILE", "DOCKER_CONFIG", "RELEASE_COMPOSE_FILES", "RELEASE_ENV_FILE"):
        if key in values:
            raise Failure("INVALID_CLOUD_ENV_FILE")
    child["ENV_FILE"] = str(env_file)
    files = compose_files(environment)
    child["COMPOSE_FILES"] = " ".join("-f " + str(path) for path in files)
    return child, files, env_file


def run(command, child, timeout=30):
    try:
        result = subprocess.run(command, env=child, cwd=ROOT, capture_output=True, text=True, timeout=timeout)
        if result.returncode:
            raise Failure("CLOUD_COMMAND_FAILED")
        return result.stdout
    except (OSError, subprocess.TimeoutExpired):
        raise Failure("CLOUD_COMMAND_FAILED") from None


def render(environment, child, files, env_file):
    command = ["docker", "compose", "--env-file", str(env_file), "-p", "csp-" + environment]
    for path in files:
        command += ["-f", str(path)]
    try:
        model = json.loads(run(command + ["config", "--format", "json"], child))
        checked(environment, model, child["CLOUD_WEB_BIND"])
        return model
    except (ValueError, KeyError, TypeError):
        raise Failure("INVALID_CLOUD_COMPOSE") from None


def checked(environment, model, web_bind):
    expected = set(PORTS)
    if (model.get("name") != "csp-" + environment or set(model.get("services", {})) != expected
            or model.get("volumes", {}).get("pgdata", {}).get("name") != "csp-" + environment + "-pgdata"
            or model.get("networks", {}).get("csp", {}).get("name") != "csp-" + environment + "_csp"):
        raise Failure("INVALID_CLOUD_ISOLATION")
    prefix = 20000 if environment == "test" else 30000
    for name, service in model["services"].items():
        ports = service.get("ports", [])
        target = 5432 if name == "postgres" else 80 if name == "web" else 8080
        if (len(ports) != 1 or ports[0].get("host_ip") != (web_bind if name == "web" else
                ".".join(("127", "0", "0", "1"))) or ports[0].get("target") != target
                or str(ports[0].get("published")) != str(prefix + PORTS[name])):
            raise Failure("INVALID_CLOUD_PORTS")
        if (int(service.get("mem_limit", 0)) <= 0 or float(service.get("cpus", 0)) <= 0
                or int(service.get("pids_limit", 0)) <= 0
                or service.get("logging", {}).get("options") != {"max-size": "10m", "max-file": "3"}):
            raise Failure("INVALID_CLOUD_RESOURCES")
        if environment == "prod" and "build" in service:
            raise Failure("CLOUD_PRODUCTION_BUILD_FORBIDDEN")
        if name in APPS and service.get("environment", {}).get("SPRING_PROFILES_ACTIVE") != environment:
            raise Failure("INVALID_CLOUD_PROFILE")
    return model
