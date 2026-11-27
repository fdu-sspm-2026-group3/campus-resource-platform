"""REQ-P-014: an unchanged gateway must follow recreated backend containers."""
import ipaddress
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
SERVICES = ("d-identity", "d-space", "d-notify", "m1-seat", "m2-room", "m3-ticket")
PATHS = ("/api/d/identity/v1/auth/register", "/api/d/space/v1/rooms",
         "/api/d/notify/v1/inbox", "/api/m1/v1/rooms", "/api/m2/v1/room-bookings",
         "/api/m3/v1/tickets", "/api/d/space/v2/rooms",
         "/api/m2/v2/room-bookings", "/api/m2/v2/approval-rules")


class GatewayDnsTest(unittest.TestCase):
    def test_req_p_014_recreated_services_do_not_route_to_reused_old_address(self):
        image = os.environ.get("WEB_DNS_IMAGE", "csp-test-web:latest")
        prefix = "csp-dns-test-" + uuid.uuid4().hex[:10]
        network, gateway, old, new, trap = (prefix + x for x in ("-net", "-web", "-old", "-new", "-trap"))
        names = []

        def docker(*args):
            return subprocess.check_output(["docker", *args], text=True, stderr=subprocess.PIPE).strip()

        def backend(name, address, config, aliases=False):
            args = ["run", "-d", "--pull=never", "--name", name, "--network", network,
                    "--ip", address, "--memory", "64m", "--cpus", "0.25", "--pids-limit", "64",
                    "--mount", "type=bind,src=" + str(config) + ",dst=/etc/nginx/conf.d/default.conf,readonly"]
            if aliases:
                for alias in SERVICES:
                    args += ["--network-alias", alias]
            docker(*args, image)
            names.append(name)

        def response(path):
            return docker("exec", gateway, "curl", "-fsS", "--max-time", "2",
                          "http://127.0.0.1" + path)

        with tempfile.TemporaryDirectory(prefix=prefix, dir=os.environ.get("TMPDIR", "/tmp")) as temporary:
            folder = Path(temporary)
            configs = {}
            for marker in ("OLD", "NEW", "TRAP"):
                configs[marker] = folder / (marker + ".conf")
                configs[marker].write_text('server { listen 8080; location / { return 200 "' + marker + '"; } }\n')
            try:
                docker("network", "create", network)
                subnet = json.loads(docker("network", "inspect", network))[0]["IPAM"]["Config"][0]["Subnet"]
                base = ipaddress.ip_network(subnet).network_address
                old_ip, new_ip = str(base + 10), str(base + 11)
                backend(old, old_ip, configs["OLD"], True)
                docker("run", "-d", "--pull=never", "--name", gateway, "--network", network,
                       "--memory", "128m", "--cpus", "0.25", "--pids-limit", "64",
                       "--mount", "type=bind,src=" + str(ROOT / "infra/docker/web/nginx.conf")
                       + ",dst=/etc/nginx/conf.d/default.conf,readonly", image)
                names.append(gateway)
                for _ in range(20):
                    try:
                        if response(PATHS[0]) == "OLD":
                            break
                    except subprocess.CalledProcessError:
                        pass
                    time.sleep(.2)
                for path in PATHS:
                    self.assertEqual("OLD", response(path))
                missing = docker("exec", gateway, "curl", "-sS", "--max-time", "2",
                                 "-w", "\n%{http_code}", "http://127.0.0.1/api/unknown/v1/items")
                body, code = missing.rsplit("\n", 1)
                self.assertEqual("404", code, "未知 API 不能返回 SPA 的 200 HTML")
                self.assertEqual("API_NOT_FOUND", json.loads(body)["code"])
                self.assertTrue(json.loads(body)["traceId"])
                docker("rm", "-f", old)
                names.remove(old)
                backend(trap, old_ip, configs["TRAP"])
                backend(new, new_ip, configs["NEW"], True)
                deadline = time.monotonic() + 12
                while time.monotonic() < deadline:
                    try:
                        actual = [response(path) for path in PATHS]
                        if actual == ["NEW"] * len(PATHS):
                            break
                    except subprocess.CalledProcessError:
                        actual = ["unreachable"]
                    time.sleep(.3)
                self.assertEqual(["NEW"] * len(PATHS), actual,
                                 "网关未重启，必须解析新容器地址，不能请求旧地址上的其他服务")
            finally:
                for name in reversed(names):
                    subprocess.run(["docker", "rm", "-f", name], capture_output=True)
                subprocess.run(["docker", "network", "rm", network], capture_output=True)


if __name__ == "__main__":
    unittest.main()
