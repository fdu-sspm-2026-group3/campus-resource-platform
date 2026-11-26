#!/usr/bin/env python3
"""Explicit runner lifecycle; bootstrap never registers a privileged deployment runner."""
import os
import posixpath
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
from identity_secret_files import Failure, path_checked
from cloud_oci import file_digest

MAX_RUNNER_DOWNLOAD = 536870912


def release_checked(version, checksum):
    if not re.fullmatch(r"2\.[0-9]+\.[0-9]+", version or ""):
        raise Failure("RUNNER_VERSION_REQUIRED")
    if not re.fullmatch(r"[a-f0-9]{64}", checksum or ""):
        raise Failure("RUNNER_CHECKSUM_REQUIRED")
    return ("https://github.com/actions/runner/releases/download/v" + version
            + "/actions-runner-linux-x64-" + version + ".tar.gz")


def download(url, checksum, destination):
    if not re.fullmatch(r"https://github\.com/actions/runner/releases/download/v2\.[0-9]+\.[0-9]+/"
                        r"actions-runner-linux-x64-2\.[0-9]+\.[0-9]+\.tar\.gz", url or ""):
        raise Failure("UNTRUSTED_RUNNER_DOWNLOAD")
    destination = Path(destination)
    try:
        subprocess.run(["curl", "--fail", "--show-error", "--silent", "--location", "--proto", "=https",
                        "--proto-redir", "=https", "--connect-timeout", "10", "--max-time", "300",
                        "--max-filesize", str(MAX_RUNNER_DOWNLOAD), url, "-o", str(destination)], check=True,
                       capture_output=True, timeout=310)
        if file_digest(destination) != checksum:
            raise Failure("RUNNER_CHECKSUM_MISMATCH")
    except (OSError, subprocess.SubprocessError):
        raise Failure("RUNNER_DOWNLOAD_FAILED") from None
    except Failure:
        destination.unlink(missing_ok=True)
        raise


def runner_directory():
    path = Path(os.path.abspath(os.getenv("CLOUD_RUNNER_DIR") or "/opt/csp-runner"))
    for part in (path, *path.parents):
        if part.is_symlink() or (part / ".git").exists():
            raise Failure("UNSAFE_RUNNER_DIRECTORY")
    if not path.is_dir() or path.stat().st_uid != os.getuid() or path.stat().st_mode & 0o022:
        raise Failure("UNSAFE_RUNNER_DIRECTORY")
    return path


def unpack(archive_path, target):
    with tarfile.open(archive_path, "r:gz") as archive:
        members = archive.getmembers()
        if sum(member.size for member in members) > 2_147_483_648:
            raise Failure("UNSAFE_RUNNER_ARCHIVE")
        file_names = {posixpath.normpath(member.name) for member in members if member.isfile()}
        normalized = [posixpath.normpath(member.name) for member in members]
        if len(normalized) != len(set(normalized)):
            raise Failure("UNSAFE_RUNNER_ARCHIVE")
        for member in members:
            name = Path(member.name)
            if name.is_absolute() or ".." in name.parts or not (member.isfile() or member.isdir() or member.issym()):
                raise Failure("UNSAFE_RUNNER_ARCHIVE")
            if member.issym():
                resolved = posixpath.normpath(posixpath.join(posixpath.dirname(member.name), member.linkname))
                if (Path(member.linkname).is_absolute() or resolved not in file_names
                        or resolved == ".." or resolved.startswith("../")):
                    raise Failure("UNSAFE_RUNNER_ARCHIVE")
        for member in members:
            if member.issym():
                continue
            output = target / member.name
            if member.isdir():
                output.mkdir(mode=0o755, parents=True, exist_ok=True)
            else:
                output.parent.mkdir(mode=0o755, parents=True, exist_ok=True)
                with archive.extractfile(member) as source, output.open("xb") as destination:
                    shutil.copyfileobj(source, destination)
                output.chmod(0o755 if member.mode & 0o111 else 0o644)
        # Create links last: no archive output can traverse an earlier link.
        for member in members:
            if member.issym():
                output = target / member.name
                output.parent.mkdir(mode=0o755, parents=True, exist_ok=True)
                output.symlink_to(member.linkname)


def archive_binary_checked(staging):
    if not all((staging / name).is_file() for name in (
            "config.sh", "bin/systemd.svc.sh.template", "bin/Runner.Listener")):
        raise Failure("UNSAFE_RUNNER_ARCHIVE")
    with (staging / "bin/Runner.Listener").open("rb") as stream:
        header = stream.read(20)
    if header[:4] != b"\x7fELF" or header[4] != 2 or int.from_bytes(header[18:20], "little") != 62:
        raise Failure("RUNNER_AMD64_BINARY_REQUIRED")


def import_archive(target, value, version, checksum):
    release_checked(version, checksum)
    if not value or not Path(value).is_absolute():
        raise Failure("RUNNER_ARCHIVE_REQUIRED")
    source = path_checked(value)
    if source.name != "actions-runner-linux-x64-" + version + ".tar.gz":
        raise Failure("RUNNER_ARCHIVE_VERSION_MISMATCH")
    target = Path(target)
    for part in (target, *target.parents):
        if part.is_symlink() or (part / ".git").exists():
            raise Failure("UNSAFE_RUNNER_DIRECTORY")
    original = target.stat()
    parent = target.parent.stat()
    if (not stat.S_ISDIR(original.st_mode) or original.st_uid != os.getuid()
            or stat.S_IMODE(original.st_mode) != 0o700 or parent.st_uid != os.getuid()
            or stat.S_IMODE(parent.st_mode) != 0o700 or source.is_relative_to(target)):
        raise Failure("UNSAFE_RUNNER_DIRECTORY")
    if any(target.iterdir()):
        raise Failure("RUNNER_DIRECTORY_NOT_EMPTY")
    descriptor = os.open(source, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(descriptor, "rb") as stream:
        info = os.fstat(stream.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or stat.S_IMODE(info.st_mode) not in (0o600, 0o400) or info.st_nlink != 1
                or info.st_size > MAX_RUNNER_DOWNLOAD):
            raise Failure("UNSAFE_RUNNER_ARCHIVE")
        with tempfile.TemporaryDirectory(prefix=".runner-import-", dir=target.parent) as folder:
            private = Path(folder)
            copied = private / "runner.tar.gz"
            with copied.open("xb") as output:
                remaining = info.st_size
                while remaining:
                    chunk = stream.read(min(1_048_576, remaining))
                    if not chunk:
                        break
                    output.write(chunk)
                    remaining -= len(chunk)
                if remaining or stream.read(1):
                    raise Failure("RUNNER_CHECKSUM_MISMATCH")
            if copied.stat().st_size != info.st_size or file_digest(copied) != checksum:
                raise Failure("RUNNER_CHECKSUM_MISMATCH")
            staging = private / "staging"
            staging.mkdir(mode=0o700)
            unpack(copied, staging)
            archive_binary_checked(staging)
            current = target.stat()
            if (current.st_dev, current.st_ino, current.st_uid, current.st_mode) != (
                    original.st_dev, original.st_ino, original.st_uid, original.st_mode) or any(target.iterdir()):
                raise Failure("RUNNER_DIRECTORY_CHANGED")
            os.replace(staging, target)
            directory = os.open(target.parent, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(directory)
            finally:
                os.close(directory)


def execute(operation):
    if operation == "probe":
        probe()
        return
    if sys.platform != "linux" or os.uname().machine != "x86_64":
        raise Failure("LINUX_AMD64_RUNNER_REQUIRED")
    target = runner_directory()
    if operation == "import":
        if os.getuid() == 0:
            raise Failure("RUNNER_NON_ROOT_USER_REQUIRED")
        import_archive(target, os.getenv("CLOUD_RUNNER_ARCHIVE"),
                       os.getenv("CLOUD_RUNNER_VERSION"), os.getenv("CLOUD_RUNNER_SHA256"))
    elif operation == "download":
        if any(target.iterdir()):
            raise Failure("RUNNER_DIRECTORY_NOT_EMPTY")
        checksum = os.getenv("CLOUD_RUNNER_SHA256")
        url = release_checked(os.getenv("CLOUD_RUNNER_VERSION"), checksum)
        with tempfile.TemporaryDirectory(prefix=".runner-", dir=target.parent) as folder:
            private = Path(folder)
            archive = private / "runner.tar.gz"
            download(url, checksum, archive)
            staging = private / "staging"
            staging.mkdir()
            unpack(archive, staging)
            if not (staging / "config.sh").is_file() or not (staging / "bin/systemd.svc.sh.template").is_file():
                raise Failure("UNSAFE_RUNNER_ARCHIVE")
            for item in staging.iterdir():
                shutil.move(str(item), target / item.name)
    elif operation == "register":
        if os.getuid() == 0:
            raise Failure("RUNNER_NON_ROOT_USER_REQUIRED")
        if (target / ".runner").exists():
            raise Failure("RUNNER_ALREADY_REGISTERED")
        url = os.getenv("CLOUD_RUNNER_URL") or ""
        if url != "https://github.com/fdu-sspm-2026-group3/campus-resource-platform":
            raise Failure("UNTRUSTED_RUNNER_REPOSITORY")
        name = os.getenv("CLOUD_RUNNER_NAME") or ""
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name):
            raise Failure("RUNNER_NAME_REQUIRED")
        token_file = path_checked(os.getenv("CLOUD_RUNNER_TOKEN_FILE"))
        token = token_file.read_text().strip()
        if not re.fullmatch(r"[A-Za-z0-9_-]{20,256}", token):
            raise Failure("INVALID_RUNNER_TOKEN")
        child = dict(os.environ, RUNNER_INPUT_TOKEN=token)
        subprocess.run([str(target / "config.sh"), "--unattended", "--url", url, "--name", name,
                        "--labels", "csp-cloud", "--work", "_work"], cwd=target, env=child,
                       check=True, capture_output=True, timeout=120)
    elif operation == "service":
        user = os.getenv("CLOUD_RUNNER_USER") or ""
        if not re.fullmatch(r"[a-z_][a-z0-9_-]{0,31}", user) or user == "root":
            raise Failure("RUNNER_NON_ROOT_USER_REQUIRED")
        if not (target / ".runner").is_file():
            raise Failure("RUNNER_NOT_REGISTERED")
        subprocess.run(["sudo", str(target / "svc.sh"), "install", user], cwd=target, check=True, timeout=60)
        subprocess.run(["sudo", str(target / "svc.sh"), "start"], cwd=target, check=True, timeout=60)
    else:
        raise Failure("INVALID_RUNNER_OPERATION")
    print("CLOUD_RUNNER_" + operation.upper() + "_COMPLETE")


def probe():
    target = runner_directory()
    version = os.getenv("CLOUD_RUNNER_VERSION")
    checksum = os.getenv("CLOUD_RUNNER_SHA256")
    url = release_checked(version, checksum)
    archive = target / ("actions-runner-linux-x64-" + version + ".tar.gz")
    if archive.exists():
        if file_digest(archive) != checksum:
            raise Failure("RUNNER_CHECKSUM_MISMATCH")
    else:
        download(url, checksum, archive)
    with tempfile.TemporaryDirectory(prefix=".probe-", dir=target) as folder:
        staging = Path(folder)
        unpack(archive, staging)
        archive_binary_checked(staging)
    print("CLOUD_RUNNER_ARCHIVE_READY version=" + version + " sha256=" + checksum
          + " platform=linux/amd64 registration=not-started")


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2:
            raise Failure("INVALID_RUNNER_OPERATION")
        execute(sys.argv[1])
    except (Failure, OSError, subprocess.SubprocessError, tarfile.TarError) as failure:
        print(str(failure) if isinstance(failure, Failure) else "RUNNER_OPERATION_FAILED", file=sys.stderr)
        sys.exit(1)
