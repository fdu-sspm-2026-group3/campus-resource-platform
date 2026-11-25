"""REQ-P-014: recreate an isolated real container from its inspected runtime facts."""
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class SnapshotDockerTest(unittest.TestCase):
    def test_req_p_014_real_docker_preserves_image_literal_env_limits_and_health_without_registry(self):
        module = importlib.import_module("cloud_identity_apply")
        image = os.environ["CLOUD_SNAPSHOT_PROBE_IMAGE"]
        project = "csp-identity-probe-" + uuid.uuid4().hex[:8]
        network = project + "_csp"
        name = project + "-m1-seat-1"
        command = ["docker", "run", "-d", "--pull=never", "--name", name, "--network", network,
                   "--memory", "128m", "--memory-swap", "256m", "--cpus", "0.25", "--pids-limit", "64",
                   "--log-driver", "json-file", "--log-opt", "max-size=10m", "--log-opt", "max-file=3",
                   "--restart", "unless-stopped", "--health-cmd", "true", "--health-interval", "1s",
                   "-e", "D_NOTIFY_M1_TOKEN=old.fixture.token", "-e", "LITERAL_VALUE=dollar$fixture",
                   "--label", "com.docker.compose.project=" + project,
                   "--label", "com.docker.compose.service=m1-seat", "--label", "com.docker.compose.container-number=1",
                   "--label", "com.docker.compose.config-hash=fixture",
                   "--label", "com.docker.compose.oneoff=False",
                   "--entrypoint", "/bin/sh", image, "-c", "while :; do sleep 1; done"]
        subprocess.run(["docker", "network", "create", network], check=True, capture_output=True)
        try:
            subprocess.run(command, check=True, capture_output=True, timeout=30)
            before = json.loads(subprocess.check_output(["docker", "inspect", name]))[0]
            # Snapshot uses the production project/network; replace only isolation identifiers and test port.
            before["NetworkSettings"]["Networks"][module.NETWORK] = before["NetworkSettings"]["Networks"].pop(network)
            model = module.snapshot(before, "m1-seat")
            model["name"] = project
            model["networks"]["csp"]["name"] = network
            selected = model["services"]["m1-seat"]
            selected["ports"] = []
            selected["environment"]["D_NOTIFY_M1_TOKEN"] = "new.fixture.token"
            with tempfile.TemporaryDirectory() as folder:
                path = Path(folder) / "compose.json"
                path.write_text(json.dumps(module.escaped(model)))
                path.chmod(0o600)
                result = subprocess.run(["docker", "compose", "-p", project, "-f", str(path), "up", "--wait",
                                         "--wait-timeout", "30", "-d", "--no-build", "--pull", "never",
                                         "--no-deps", "--force-recreate", "m1-seat"],
                                        capture_output=True, text=True, timeout=45)
                self.assertEqual(0, result.returncode, result.stderr)
            after = json.loads(subprocess.check_output(["docker", "inspect", name]))[0]
            self.assertNotEqual(before["Id"], after["Id"])
            self.assertEqual(before["Image"], after["Image"])
            self.assertEqual("healthy", after["State"]["Health"]["Status"])
            values = module.environment(after)
            self.assertEqual("new.fixture.token", values["D_NOTIFY_M1_TOKEN"])
            self.assertEqual("dollar$fixture", values["LITERAL_VALUE"])
            for key in ("Memory", "MemorySwap", "NanoCpus", "PidsLimit", "LogConfig", "RestartPolicy", "ShmSize"):
                self.assertEqual(before["HostConfig"][key], after["HostConfig"][key], key)
            for key in ("User", "WorkingDir", "Entrypoint", "Cmd", "Healthcheck"):
                self.assertEqual(before["Config"][key], after["Config"][key], key)
        finally:
            subprocess.run(["docker", "rm", "-f", name], capture_output=True, timeout=15)
            subprocess.run(["docker", "network", "rm", network], capture_output=True, timeout=15)


if __name__ == "__main__":
    unittest.main()
