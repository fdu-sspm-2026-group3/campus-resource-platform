"""One inode and ownership policy for cloud deploys and identity applications."""
from contextlib import contextmanager
import fcntl
import os
import stat
from cloud_config import Failure, outside_checkout


@contextmanager
def deployment_lock(path):
    path = outside_checkout(path)
    parent = path.parent.stat()
    if parent.st_uid != os.getuid() or stat.S_IMODE(parent.st_mode) != 0o700:
        raise Failure("UNSAFE_CLOUD_LOCK_DIRECTORY")
    descriptor = os.open(path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "r+") as stream:
        info = os.fstat(stream.fileno())
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or stat.S_IMODE(info.st_mode) != 0o600 or info.st_nlink != 1):
            raise Failure("UNSAFE_CLOUD_LOCK_FILE")
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Failure("CLOUD_DEPLOYMENT_BUSY") from None
        try:
            yield
        finally:
            fcntl.flock(stream, fcntl.LOCK_UN)
