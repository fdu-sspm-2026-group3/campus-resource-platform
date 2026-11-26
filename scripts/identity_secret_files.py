"""Restricted secret files and bounded HTTP for the identity operator client."""
from contextlib import contextmanager
import fcntl
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import stat
import tempfile
import time
from urllib.parse import urlsplit


class Failure(Exception):
    """Only a stable, non-secret error code may reach the console."""


def path_checked(value, write=False):
    if not value:
        raise Failure("SECRET_FILE_REQUIRED")
    path = Path(os.path.abspath(value))
    for part in (path, *path.parents):
        if part.is_symlink() or (part / ".git").exists():
            raise Failure("UNSAFE_SECRET_FILE")
    if write:
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = path.parent.stat()
    if info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) != 0o700:
        raise Failure("UNSAFE_SECRET_FILE")
    if path.exists():
        info = path.stat()
        allowed = (0o600,) if write else (0o600, 0o400)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) not in allowed:
            raise Failure("UNSAFE_SECRET_FILE")
    return path


def read_json(path):
    path = path_checked(path)
    try:
        value = json.loads(path.read_text())
        if not isinstance(value, dict):
            raise ValueError()
        return value
    except (OSError, ValueError):
        raise Failure("INVALID_SECRET_FILE") from None


@contextmanager
def locked(path):
    path = path_checked(str(path) + ".lock", write=True)
    descriptor = os.open(path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "r+") as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        yield


def write_text(path, contents):
    path = path_checked(path, write=True)
    descriptor, temporary = tempfile.mkstemp(prefix=".identity-", dir=path.parent)
    try:
        with os.fdopen(descriptor, "w") as stream:
            os.fchmod(stream.fileno(), 0o600)
            stream.write(contents)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        folder = os.open(path.parent, os.O_DIRECTORY)
        try:
            os.fsync(folder)
        finally:
            os.close(folder)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def write_json(path, data):
    write_text(path, json.dumps(data, ensure_ascii=False, indent=2) + "\n")


TOKEN_NAMES = {"D_IDENTITY_AUDIT_TOKEN", "D_SPACE_AUDIT_TOKEN", "M1_CHECKIN_CONFIG_TOKEN",
               "D_NOTIFY_M1_TOKEN", "M2_SERVICE_TOKEN", "M3_SERVICE_TOKEN", "D_NOTIFY_M3_TOKEN",
               "M3_IDENTITY_SERVICE_TOKEN"}
TOKEN_FORMAT = re.compile(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\Z")


def read_environment(path):
    path = path_checked(path)
    values = {}
    if path.exists():
        for line in path.read_text().splitlines():
            if not line:
                continue
            key, separator, value = line.partition("=")
            if (not separator or key not in TOKEN_NAMES
                    or value and not TOKEN_FORMAT.fullmatch(value)):
                raise Failure("INVALID_TOKEN_ENV")
            values[key] = value
    return values


def update_environment(path, names, token):
    if isinstance(names, str):
        names = (names,)
    with locked(path):
        path = path_checked(path, write=True)
        values = read_environment(path)
        if not names or any(name not in TOKEN_NAMES for name in names) or token is not None and not TOKEN_FORMAT.fullmatch(token):
            raise Failure("INVALID_TOKEN_ENV")
        # An explicit empty value overrides an older value in the base environment file.
        # All purposes for one service change under this lock and a single atomic replace.
        for name in names:
            values[name] = token or ""
        write_text(path, "".join(key + "=" + value + "\n" for key, value in sorted(values.items())))


class Api:
    def __init__(self, url):
        self.url = urlsplit(url)
        host = self.url.hostname
        try:
            loopback = host == "localhost" or ipaddress.ip_address(host).is_loopback
        except (ValueError, TypeError):
            loopback = host == "localhost"
        if (self.url.scheme not in ("http", "https") or not host
                or self.url.username or self.url.password or self.url.query or self.url.fragment
                or self.url.path.rstrip("/") != "/api/d/identity/v1"
                or self.url.scheme == "http" and not loopback):
            raise Failure("UNSAFE_ENDPOINT")

    def call(self, path, body=None, token=None, key=None, method="POST"):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        if key:
            headers["Idempotency-Key"] = key
        encoded = None if body is None else json.dumps(body).encode()
        for attempt in range(3):
            connection = None
            try:
                kind = http.client.HTTPSConnection if self.url.scheme == "https" else http.client.HTTPConnection
                connection = kind(self.url.hostname, self.url.port, timeout=1)
                connection.connect()
                connection.sock.settimeout(3)
                connection.request(method, self.url.path.rstrip("/") + path, body=encoded, headers=headers)
                response = connection.getresponse()
                data = response.read(1_048_577)
                if len(data) > 1_048_576:
                    raise Failure("INVALID_RESPONSE")
                if response.status >= 500 and attempt < 2:
                    time.sleep(.1)
                    continue
                if not 200 <= response.status < 300:
                    raise Failure("HTTP_" + str(response.status))
                try:
                    return json.loads(data) if data else None
                except ValueError:
                    raise Failure("INVALID_RESPONSE") from None
            except (OSError, http.client.HTTPException):
                if attempt == 2:
                    raise Failure("CONNECTION_FAILED") from None
                time.sleep(.1)
            finally:
                if connection is not None:
                    connection.close()
