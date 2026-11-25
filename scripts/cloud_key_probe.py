"""Read keys only inside an existing identity image as UID10001; return public metadata."""
import json
import os
from pathlib import Path
import re
import stat
import subprocess
from identity_secret_files import Failure

TARGETS = ("/home/csp/.csp/identity", "/home/csp/.csp/identity-receipts")
SHELL = r"""set -eu
test "$(id -u)" = 10001 && test "$(id -u csp)" = 10001
for item in /home/csp/.csp/identity/signing.jwk /home/csp/.csp/identity-receipts/mac.key; do
  parent=${item%/*}
  test ! -L "$parent" && test -d "$parent"
  test ! -e "$parent/.git"
  test "$(stat -c %u "$parent")" = 10001 && test "$(stat -c %a "$parent")" = 700
  test ! -L "$item" && test -f "$item"
  test "$(stat -c %u "$item")" = 10001 && test "$(stat -c %h "$item")" = 1
  mode=$(stat -c %a "$item")
  test "$mode" = 600 || test "$mode" = 400
  test "$(stat -c %s "$item")" -le 65536
done
java -Dloader.main=com.fudan.csp.didentity.infrastructure.SigningKeyCommand \
  -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  inspect /home/csp/.csp/identity/signing.jwk
java -Dloader.main=com.fudan.csp.didentity.infrastructure.ReceiptSecretCommand \
  -cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  inspect /home/csp/.csp/identity-receipts/mac.key
"""


def directory_checked(value):
    if not isinstance(value, (str, Path)) or not Path(value).is_absolute():
        raise Failure("UNSAFE_CLOUD_KEY_DIRECTORY")
    path = Path(os.path.abspath(value))
    if any(character in str(path) for character in (",", "\n", "\r", "\x00")):
        raise Failure("UNSAFE_CLOUD_KEY_DIRECTORY")
    for part in (path, *path.parents):
        info = part.lstat()
        if stat.S_ISLNK(info.st_mode):
            raise Failure("UNSAFE_CLOUD_KEY_DIRECTORY")
        try:
            (part / ".git").lstat()
        except FileNotFoundError:
            pass
        except PermissionError:
            # This is the private secret directory itself; inspect no entries as the caller.
            if part != path or info.st_uid != 10001 or stat.S_IMODE(info.st_mode) != 0o700:
                raise Failure("UNSAFE_CLOUD_KEY_DIRECTORY") from None
        else:
            raise Failure("UNSAFE_CLOUD_KEY_DIRECTORY")
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != 10001 or stat.S_IMODE(info.st_mode) != 0o700:
        raise Failure("UNSAFE_CLOUD_KEY_DIRECTORY")
    return path


def command(arguments):
    child = {key: value for key, value in os.environ.items()
             if key in ("PATH", "HOME", "TMPDIR", "DOCKER_HOST", "SSH_AUTH_SOCK")}
    try:
        result = subprocess.run(arguments, env=child, capture_output=True, text=True, timeout=60)
        if result.returncode or len(result.stdout) > 1_048_576:
            raise Failure("CLOUD_KEY_PROBE_FAILED")
        return result.stdout
    except (OSError, subprocess.SubprocessError):
        raise Failure("CLOUD_KEY_PROBE_FAILED") from None


def image_selected(directories, environment):
    explicit = os.getenv("CLOUD_KEY_PROBE_IMAGE")
    if explicit:
        image = explicit
    else:
        project = "csp-" + environment
        ids = command(["docker", "ps", "-q", "--filter", "label=com.docker.compose.project=" + project,
                       "--filter", "label=com.docker.compose.service=d-identity"]).split()
        if len(ids) != 1 or not re.fullmatch(r"[a-f0-9]{12,64}", ids[0]):
            raise Failure("CLOUD_KEY_PROBE_IMAGE_REQUIRED")
        container = json.loads(command(["docker", "inspect", ids[0]]))[0]
        labels = container["Config"].get("Labels") or {}
        if (labels.get("com.docker.compose.project") != project
                or labels.get("com.docker.compose.service") != "d-identity"
                or not container["State"].get("Running")
                or container["State"].get("Health", {}).get("Status") != "healthy"):
            raise Failure("CLOUD_KEY_PROBE_CONTAINER_MISMATCH")
        mounts = {mount["Destination"]: mount for mount in container.get("Mounts", [])}
        for directory, target in zip(directories, TARGETS):
            mount = mounts.get(target, {})
            if mount.get("Type") != "bind" or mount.get("RW") or mount.get("Source") != str(directory):
                raise Failure("CLOUD_KEY_PROBE_MOUNT_MISMATCH")
        image = container["Image"]
    if not re.fullmatch(r"sha256:[a-f0-9]{64}", image):
        raise Failure("CLOUD_KEY_PROBE_IMAGE_REQUIRED")
    info = json.loads(command(["docker", "image", "inspect", image]))[0]
    config = info["Config"]
    if (info.get("Id") != image or info.get("Os") != "linux" or info.get("Architecture") != "amd64"
            or config.get("User") not in ("csp", "10001", "10001:10001")
            or "SERVICE_NAME=d-identity" not in config.get("Env", [])):
        raise Failure("CLOUD_KEY_PROBE_IMAGE_MISMATCH")
    return image


def probe(directories, environment):
    try:
        image = image_selected(directories, environment)
        arguments = ["docker", "run", "--rm", "--pull", "never", "--user", "10001:10001",
                     "--network", "none", "--read-only", "--cap-drop", "ALL",
                     "--security-opt", "no-new-privileges", "--memory", "256m", "--cpus", "0.5",
                     "--pids-limit", "64", "--env", "JAVA_TOOL_OPTIONS=",
                     "--entrypoint", "/bin/sh"]
        for directory, target in zip(directories, TARGETS):
            arguments += ["--mount", "type=bind,src=" + str(directory) + ",dst=" + target + ",readonly"]
        text = command(arguments + [image, "-c", SHELL])
        match = re.fullmatch(r"KEY_READY ([A-Za-z0-9._-]{1,128})\nRECEIPT_KEY_READY ([a-f0-9]{64})\n?", text)
        if not match:
            raise Failure("CLOUD_KEY_PROBE_INVALID_METADATA")
        return {"kid": match[1], "receiptFingerprint": match[2]}
    except (ValueError, TypeError, KeyError, IndexError):
        raise Failure("CLOUD_KEY_PROBE_INVALID_METADATA") from None
