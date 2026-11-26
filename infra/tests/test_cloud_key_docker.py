"""REQ-P-014: actual identity Java inspectors run readonly as UID10001 with public output."""
import importlib
import os
from pathlib import Path
import re
import subprocess
import sys
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class DockerKeyProbeTest(unittest.TestCase):
    def test_req_p_014_actual_java_readonly_probe_and_foreign_uid_denial(self):
        module = importlib.import_module("cloud_key_probe")
        image = os.environ["CLOUD_KEY_DOCKER_PROBE_IMAGE"]
        volume = "csp-key-probe-" + uuid.uuid4().hex[:8]
        subprocess.run(["docker", "volume", "create", volume], check=True, capture_output=True)
        try:
            initialize = (
                "set -eu; mkdir /keys/rsa /keys/receipts; chmod 700 /keys/rsa /keys/receipts; "
                "chown 10001:10001 /keys/rsa /keys/receipts")
            subprocess.run(["docker", "run", "--rm", "--pull", "never", "--user", "0", "--network", "none",
                            "--mount", "type=volume,src=" + volume + ",dst=/keys",
                            "--entrypoint", "/bin/sh", image, "-c", initialize],
                           check=True, capture_output=True, timeout=30)
            commands = (
                "set -eu; java -Dloader.main=com.fudan.csp.didentity.infrastructure.SigningKeyCommand "
                "-cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher init /keys/rsa/signing.jwk; "
                "java -Dloader.main=com.fudan.csp.didentity.infrastructure.ReceiptSecretCommand "
                "-cp /app/app.jar org.springframework.boot.loader.launch.PropertiesLauncher init /keys/receipts/mac.key")
            initialized = subprocess.run([
                "docker", "run", "--rm", "--pull", "never", "--user", "10001:10001", "--network", "none",
                "--env", "JAVA_TOOL_OPTIONS=", "--mount", "type=volume,src=" + volume + ",dst=/keys",
                "--entrypoint", "/bin/sh", image, "-c", commands],
                capture_output=True, text=True, timeout=30)
            self.assertEqual(0, initialized.returncode, initialized.stderr)
            probe = ["docker", "run", "--rm", "--pull", "never", "--user", "10001:10001", "--network", "none",
                     "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                     "--memory", "256m", "--pids-limit", "64", "--env", "JAVA_TOOL_OPTIONS="]
            for subpath, target in zip(("rsa", "receipts"), module.TARGETS):
                probe += ["--mount", "type=volume,src=" + volume + ",dst=" + target +
                          ",volume-subpath=" + subpath + ",readonly"]
            result = subprocess.run(probe + ["--entrypoint", "/bin/sh", image, "-c", module.SHELL],
                                    capture_output=True, text=True, timeout=30)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertRegex(result.stdout, r"\AKEY_READY [A-Za-z0-9._-]{1,128}\nRECEIPT_KEY_READY [a-f0-9]{64}\n\Z")
            self.assertEqual(initialized.stdout, result.stdout)
            denied = list(probe)
            denied[denied.index("--user") + 1] = "10002:10002"
            result = subprocess.run(denied + ["--entrypoint", "/bin/sh", image, "-c", module.SHELL],
                                    capture_output=True, text=True, timeout=30)
            self.assertNotEqual(0, result.returncode)
            self.assertEqual("", result.stdout)
        finally:
            subprocess.run(["docker", "volume", "rm", volume], capture_output=True, timeout=15)


if __name__ == "__main__":
    unittest.main()
