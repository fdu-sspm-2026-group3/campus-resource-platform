#!/usr/bin/env python3
"""Root-only ownership handoff of an existing idle state directory and lock inode."""
import fcntl
import os
from pathlib import Path
import pwd
import re
import stat
import sys
from cloud_config import outside_checkout
from identity_secret_files import Failure


def transfer(state, username):
    if os.getuid() != 0:
        raise Failure("CLOUD_OPERATOR_ROOT_REQUIRED")
    if (not re.fullmatch(r"[a-z][a-z0-9-]{2,30}", username or "")
            or username in ("root", "csp", "nobody")):
        raise Failure("CLOUD_STATE_TARGET_USER_REQUIRED")
    account = pwd.getpwnam(username)
    if not 1000 <= account.pw_uid < 60000 or account.pw_uid == 10001:
        raise Failure("CLOUD_OPERATOR_RESERVED_USER")
    if not state or not Path(state).is_absolute():
        raise Failure("CLOUD_STATE_DIRECTORY_REQUIRED")
    state = outside_checkout(state)
    directory = os.open(state, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        lock = os.open("deploy.lock", os.O_RDWR | os.O_NOFOLLOW, dir_fd=directory)
        try:
            info, parent = os.fstat(lock), os.fstat(directory)
            if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1
                    or stat.S_IMODE(info.st_mode) != 0o600 or stat.S_IMODE(parent.st_mode) != 0o700
                    or info.st_uid != parent.st_uid or parent.st_uid not in (0, account.pw_uid)):
                raise Failure("UNSAFE_CLOUD_STATE_TRANSFER")
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise Failure("CLOUD_DEPLOYMENT_BUSY") from None
            current = os.stat("deploy.lock", dir_fd=directory, follow_symlinks=False)
            visible = state.stat()
            if (current.st_ino != info.st_ino or current.st_dev != info.st_dev
                    or visible.st_ino != parent.st_ino or visible.st_dev != parent.st_dev):
                raise Failure("CLOUD_STATE_INODE_CHANGED")
            # No recursive traversal: secret directories and configuration ownership are separate actions.
            os.fchown(lock, account.pw_uid, account.pw_gid)
            os.fchown(directory, account.pw_uid, account.pw_gid)
            os.fsync(lock)
            os.fsync(directory)
            print("CLOUD_STATE_TRANSFERRED user=" + username + " lock_inode=preserved recursive=false")
        finally:
            os.close(lock)
    finally:
        os.close(directory)


def main():
    try:
        transfer(os.getenv("CLOUD_STATE_DIR"), os.getenv("CLOUD_STATE_TRANSFER_USER"))
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except (OSError, KeyError, ValueError):
        print("CLOUD_STATE_TRANSFER_FAILED", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
