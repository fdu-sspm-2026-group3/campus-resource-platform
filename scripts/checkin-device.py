"""ADR-0004 offline issuance. No HTTP, database, deployment, or console secrets."""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import sys
import tempfile


class Failure(Exception):
    pass


def private(path, directory=False):
    for part in (path, *path.parents):
        if part.is_symlink() or (part / ".git").exists():
            raise Failure("UNSAFE_PATH")
    info = path.stat()
    kind = stat.S_ISDIR if directory else stat.S_ISREG
    if (not kind(info.st_mode) or info.st_uid != os.getuid()
            or stat.S_IMODE(info.st_mode) != (0o700 if directory else 0o600)
            or not directory and info.st_nlink != 1):
        raise Failure("UNSAFE_FILE")


def read(path, default):
    if not path.exists():
        return default
    private(path)
    if path.stat().st_size > 1_048_576:
        raise Failure("INVALID_FILE")
    try:
        return json.loads(path.read_text(), object_pairs_hook=unique)
    except (ValueError, UnicodeError):
        raise Failure("INVALID_FILE") from None


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError()
        result[key] = value
    return result


def write(path, content):
    if path.exists() or path.is_symlink():
        private(path)
    descriptor, temporary = tempfile.mkstemp(prefix=".checkin-", dir=path.parent)
    try:
        with os.fdopen(descriptor, "w") as stream:
            os.fchmod(stream.fileno(), 0o600)
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        sync_directory(path.parent)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def sync_directory(path):
    descriptor = os.open(path, os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def save(path, value):
    write(path, json.dumps(value, sort_keys=True, indent=2) + "\n")


def valid_hashes(values):
    if (not isinstance(values, dict)
            or any(not re.fullmatch(r"[1-9][0-9]*", room)
                   or not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest)
                   for room, digest in values.items())
            or len(set(values.values())) != len(values)):
        raise Failure("INVALID_HASH_CONFIG")


def apply(pending, hashes, bearer, config):
    room, token = pending["room"], pending["token"]
    if token is None:
        hashes.pop(room, None)
        save(config, hashes)
        if bearer.exists():
            bearer.unlink()
            sync_directory(bearer.parent)
    else:
        # Journal is fsynced first. A crashed invocation can finish the same key.
        write(bearer, token + "\n")
        hashes[room] = hashlib.sha256(token.encode()).hexdigest()
        save(config, hashes)


def execute(action):
    room = os.environ.get("CHECKIN_ROOM_ID", "")
    operation = os.environ.get("CHECKIN_OPERATION_ID", "")
    if not re.fullmatch(r"[1-9][0-9]*", room) or int(room) > 9223372036854775807:
        raise Failure("INVALID_ROOM")
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", operation):
        raise Failure("OPERATION_ID_REQUIRED")
    paths = []
    for name in ("CHECKIN_BEARER_FILE", "CHECKIN_HASHES_FILE", "CHECKIN_STATE_FILE"):
        value = os.environ.get(name, "")
        if not value or not Path(value).is_absolute():
            raise Failure("ABSOLUTE_PRIVATE_FILE_REQUIRED")
        path = Path(os.path.abspath(value))
        private(path.parent, directory=True)
        if path.exists() or path.is_symlink():
            private(path)
        paths.append(path)
    bearer, config, state_path = paths
    lock_path = config.with_name(config.name + ".lock")
    if len(set([*paths, lock_path])) != 4 or len({p.parent for p in paths}) != 1:
        raise Failure("FILES_MUST_BE_DISTINCT_IN_ONE_PRIVATE_DIRECTORY")
    if lock_path.exists() or lock_path.is_symlink():
        private(lock_path)
    descriptor = os.open(lock_path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "r+") as lock:
        private(lock_path)
        fcntl.flock(lock, fcntl.LOCK_EX)
        for path in paths:
            if path.exists():
                private(path)
        hashes = read(config, {})
        valid_hashes(hashes)
        state = read(state_path, {"version": 1, "operations": {}, "pending": None})
        # Reserve the configuration for an unfinished operation across process restarts.
        # Another device must not overwrite a pending journal after a crashed issuer.
        lock.seek(0)
        reservation = lock.read()
        expected_reservation = json.dumps([str(state_path), operation, action, room])
        if reservation and reservation != expected_reservation:
            raise Failure("PENDING_OPERATION_REQUIRES_ORIGINAL_REPLAY")
        context = [str(config), str(bearer), room]
        if (not isinstance(state, dict) or state.get("version") != 1
                or not isinstance(state.get("operations"), dict)):
            raise Failure("INVALID_STATE")
        pending = state.get("pending")
        if pending:
            if pending.get("context") != context or pending.get("operation") != operation or pending.get("action") != action:
                raise Failure("PENDING_OPERATION_REQUIRES_ORIGINAL_REPLAY")
            token = pending.get("token")
            if token is not None and not re.fullmatch(r"[0-9a-f]{64}", token):
                raise Failure("INVALID_STATE")
        elif operation in state["operations"]:
            if state["operations"][operation] != [action, *context]:
                raise Failure("OPERATION_ID_CONFLICT")
            if reservation:
                lock.seek(0); lock.truncate(); lock.flush(); os.fsync(lock.fileno())
            return
        else:
            if action == "issue" and (room in hashes or bearer.exists()):
                raise Failure("ALREADY_ISSUED_USE_ROTATE")
            if action == "rotate" and room not in hashes:
                raise Failure("NOT_ISSUED")
            if bearer.exists():
                token = bearer.read_text().strip()
                if not re.fullmatch(r"[0-9a-f]{64}", token) or hashes.get(room) != hashlib.sha256(token.encode()).hexdigest():
                    raise Failure("BEARER_CONFIG_MISMATCH")
            pending = {"operation": operation, "action": action, "context": context,
                       "room": room, "token": None if action == "revoke" else secrets.token_hex(32)}
            lock.seek(0); lock.truncate(); lock.write(expected_reservation); lock.flush(); os.fsync(lock.fileno())
            state["pending"] = pending
            save(state_path, state)
        apply(pending, hashes, bearer, config)
        state["operations"][operation] = [action, *context]
        state["pending"] = None
        save(state_path, state)
        lock.seek(0); lock.truncate(); lock.flush(); os.fsync(lock.fileno())


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2 or sys.argv[1] not in ("issue", "rotate", "revoke"):
            raise Failure("ACTION_REQUIRED_ISSUE_ROTATE_REVOKE")
        execute(sys.argv[1])
        print("OFFLINE_CONFIG_READY_APPLY_EXPLICITLY")
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        sys.exit(1)
    except (OSError, ValueError, TypeError, KeyError, AttributeError):
        print("PRIVATE_FILE_OPERATION_FAILED", file=sys.stderr)
        sys.exit(1)
