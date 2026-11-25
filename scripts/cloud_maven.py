"""Test-only reviewed Maven mirror secret and bounded build policy."""
import hashlib
import os
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit
from cloud_config import APPS, Failure, outside_checkout, secret_file

KEYS = ("MIRROR_URL", "TRUSTED_URLS", "SETTINGS_FILE", "CONNECT_TIMEOUT_MS",
        "READ_TIMEOUT_MS", "PHASE_TIMEOUT_SECONDS")


def url_checked(value):
    try:
        parsed = urlsplit(value)
        if (parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password
                or parsed.query or parsed.fragment or (parsed.port is not None and not 1 <= parsed.port <= 65535)
                or not re.fullmatch(r"https://[a-z0-9.-]+(?::[0-9]+)?(?:/[A-Za-z0-9_./~-]*)?", value)
                or ".." in parsed.path.split("/")):
            raise ValueError()
    except ValueError:
        raise Failure("INVALID_MAVEN_MIRROR_URL") from None
    return value.rstrip("/")


def number(key, default, minimum, maximum):
    value = os.getenv("CLOUD_MAVEN_" + key) or str(default)
    if not re.fullmatch(r"[1-9][0-9]{0,5}", value) or not minimum <= int(value) <= maximum:
        raise Failure("INVALID_MAVEN_TIMEOUT")
    return value


def settings_bytes(url):
    return ('<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0"><mirrors><mirror>'
            '<id>csp-reviewed</id><mirrorOf>*</mirrorOf><url>' + url +
            '</url></mirror></mirrors></settings>\n').encode()


def policy(environment, preparing=False):
    active = {key for key, value in os.environ.items() if key.startswith("CLOUD_MAVEN_") and value}
    if active and environment != "test":
        raise Failure("MAVEN_TEST_ONLY")
    if active - {"CLOUD_MAVEN_" + key for key in KEYS}:
        raise Failure("INVALID_MAVEN_POLICY")
    args = {
        "CSP_MAVEN_CONNECT_TIMEOUT_MS": number("CONNECT_TIMEOUT_MS", 10000, 1000, 30000),
        "CSP_MAVEN_READ_TIMEOUT_MS": number("READ_TIMEOUT_MS", 30000, 1000, 120000),
        "CSP_MAVEN_PHASE_TIMEOUT_SECONDS": number("PHASE_TIMEOUT_SECONDS", 600, 60, 900)}
    raw = [os.getenv("CLOUD_MAVEN_" + key) or "" for key in KEYS[:3]]
    result = {"args": args}
    source = "official-default"
    if any(raw):
        if not all(raw):
            raise Failure("MAVEN_MIRROR_CONFIG_REQUIRED")
        url = url_checked(raw[0])
        trusted = [url_checked(value) for value in raw[1].split(",")]
        if url not in trusted:
            raise Failure("UNTRUSTED_MAVEN_MIRROR")
        if not Path(raw[2]).is_absolute():
            raise Failure("INVALID_MAVEN_SETTINGS_PATH")
        path = outside_checkout(raw[2])
        if "test" not in path.parts:
            raise Failure("MAVEN_TEST_ONLY")
        parent = path.parent.stat()
        if parent.st_uid != os.getuid() or parent.st_mode & 0o777 != 0o700:
            raise Failure("UNSAFE_MAVEN_SETTINGS_PATH")
        expected = settings_bytes(url)
        if not preparing or path.exists():
            path = secret_file(path)
            if path.stat().st_nlink != 1 or path.read_bytes() != expected:
                raise Failure("INVALID_MAVEN_SETTINGS")
        result.update(settings=str(path), content=expected)
        source = url
    elif preparing:
        raise Failure("MAVEN_MIRROR_CONFIG_REQUIRED")
    digest = hashlib.sha256(source.encode()).hexdigest()
    args.update(CSP_MAVEN_CACHE_SCOPE="csp-maven-test-" + digest,
                CSP_MAVEN_POLICY_SHA256=hashlib.sha256(
                    (source + repr(sorted(args.items()))).encode()).hexdigest())
    return result


def apply(model, selected):
    for name, service in model["services"].items():
        if name not in APPS or not service.get("build"):
            continue
        build = service["build"]
        build.setdefault("args", {}).update(selected["args"])
        if selected.get("settings"):
            build.setdefault("secrets", []).append(
                {"source": "csp_maven_settings", "target": "csp_maven_settings"})
    if selected.get("settings"):
        model.setdefault("secrets", {})["csp_maven_settings"] = {"file": selected["settings"]}
    return model


def prepare():
    if os.getenv("CLOUD") != "1" or os.getenv("ENV") != "test":
        raise Failure("MAVEN_TEST_ONLY")
    selected = policy("test", preparing=True)
    path = Path(selected["settings"])
    if not path.exists():
        descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        with os.fdopen(descriptor, "wb") as stream:
            stream.write(selected["content"])
            stream.flush()
            os.fsync(stream.fileno())
    policy("test")
    print("CLOUD_MAVEN_SETTINGS_READY environment=test")


if __name__ == "__main__":
    try:
        if sys.argv[1:] != ["prepare"]:
            raise Failure("INVALID_MAVEN_OPERATION")
        prepare()
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        sys.exit(1)
    except OSError:
        print("CLOUD_MAVEN_SETTINGS_FAILED", file=sys.stderr)
        sys.exit(1)
