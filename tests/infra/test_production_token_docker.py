"""REQ-P-032：生产配置快照使用独立真实容器验证，不接触生产项目。"""
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))


class TokenDockerTest(unittest.TestCase):
    def test_req_p_032_same_image_rebuild_preserves_literal_environment_and_resources(self):
        mod = importlib.import_module("production_token_runtime")
        image = os.getenv("CLOUD_SNAPSHOT_PROBE_IMAGE") or "alpine:3.21"
        # 测试准备可取公共夹具，实际重建入口固定pull=never。
        exists = subprocess.run(["docker", "image", "inspect", image], capture_output=True, timeout=15)
        if exists.returncode:
            subprocess.run(["docker", "pull", image], check=True, capture_output=True, timeout=120)
        project = "csp-prod-token-probe-" + uuid.uuid4().hex[:8]
        network = project + "_csp"
        name = project + "-m1-seat-1"
        subprocess.run(["docker", "network", "create", network], check=True, capture_output=True)
        try:
            args = ["docker", "run", "-d", "--pull=never", "--name", name, "--network", network,
                    "--memory", "128m", "--memory-swap", "384m", "--cpus", "0.25", "--pids-limit", "64",
                    "--log-driver", "json-file", "--log-opt", "max-size=10m", "--log-opt", "max-file=3",
                    "--restart", "unless-stopped", "--health-cmd", "true", "--health-interval", "1s",
                    "-e", "D_NOTIFY_M1_TOKEN=old.fixture.token", "-e", "LITERAL=dollar$fixture\nnext",
                    "--label", "com.docker.compose.project=" + project,
                    "--label", "com.docker.compose.service=m1-seat",
                    "--label", "com.docker.compose.container-number=1",
                    "--label", "com.docker.compose.config-hash=fixture",
                    "--label", "com.docker.compose.oneoff=False",
                    "--entrypoint", "/bin/sh", image, "-c", "while :; do sleep 1; done"]
            subprocess.run(args, check=True, capture_output=True, timeout=30)
            before = json.loads(subprocess.check_output(["docker", "inspect", name]))[0]
            model = mod.snapshot(before, "m1-seat", project=project, network=network, ports=[])
            desired = model["services"]["m1-seat"]
            desired["environment"]["D_NOTIFY_M1_TOKEN"] = "new.fixture.token"
            with tempfile.TemporaryDirectory() as folder:
                path = Path(folder) / "compose.json"
                mod.rebuild(model, "m1-seat", path)
                self.assertEqual(0o600, path.stat().st_mode & 0o777)
            after = json.loads(subprocess.check_output(["docker", "inspect", name]))[0]
            self.assertNotEqual(before["Id"], after["Id"])
            self.assertEqual(before["Image"], after["Image"])
            self.assertEqual("healthy", after["State"]["Health"]["Status"])
            self.assertEqual(desired["environment"], mod.environment(after))
            for key in ("Memory", "MemorySwap", "NanoCpus", "PidsLimit", "LogConfig", "RestartPolicy"):
                self.assertEqual(before["HostConfig"][key], after["HostConfig"][key], key)
            for key in ("User", "WorkingDir", "Entrypoint", "Cmd", "Healthcheck"):
                self.assertEqual(before["Config"][key], after["Config"][key], key)
        finally:
            subprocess.run(["docker", "rm", "-f", name], capture_output=True, timeout=15)
            subprocess.run(["docker", "network", "rm", network], capture_output=True, timeout=15)


if __name__ == "__main__":
    unittest.main()
