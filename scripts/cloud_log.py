"""Private append-only build capture; console output contains stable status only."""
from contextlib import contextmanager
import fcntl
import os
from pathlib import Path
import stat
import subprocess
from cloud_config import ROOT, Failure, outside_checkout, run


@contextmanager
def private_log(value):
    if not value or not Path(value).is_absolute():
        raise Failure("CLOUD_BUILD_LOG_PATH_REQUIRED")
    path = outside_checkout(value)
    directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        parent = os.fstat(directory)
        if parent.st_uid != os.getuid() or stat.S_IMODE(parent.st_mode) != 0o700:
            raise Failure("UNSAFE_CLOUD_BUILD_LOG_DIRECTORY")
        descriptor = os.open(path.name, os.O_WRONLY | os.O_APPEND | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK,
                             0o600, dir_fd=directory)
        with os.fdopen(descriptor, "ab", buffering=0) as stream:
            info = os.fstat(stream.fileno())
            if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                    or stat.S_IMODE(info.st_mode) != 0o600 or info.st_nlink != 1):
                raise Failure("UNSAFE_CLOUD_BUILD_LOG_FILE")
            try:
                fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise Failure("CLOUD_BUILD_LOG_BUSY") from None
            try:
                yield stream
            finally:
                os.fsync(stream.fileno())
    finally:
        os.close(directory)


def run_build(command, child, log_file=None, timeout=3600):
    if not log_file:
        return run(command, child, timeout=timeout)
    try:
        with private_log(log_file) as stream:
            print("CLOUD_BUILD phase=compose status=running", flush=True)
            try:
                result = subprocess.run(command, env=child, cwd=ROOT, stdout=stream,
                                        stderr=subprocess.STDOUT, timeout=timeout)
            except subprocess.TimeoutExpired:
                print("CLOUD_BUILD phase=compose status=timeout", flush=True)
                raise Failure("CLOUD_BUILD_TIMEOUT") from None
            if result.returncode:
                print("CLOUD_BUILD phase=compose status=failed", flush=True)
                raise Failure("CLOUD_BUILD_FAILED")
            print("CLOUD_BUILD phase=compose status=completed", flush=True)
    except OSError:
        raise Failure("CLOUD_BUILD_LOG_IO_FAILED") from None
