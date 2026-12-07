"""REQ-P-014：真实网关保留故障状态、业务错误，并在后台恢复后自动转发。"""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
SERVICES = ("m1-seat", "m2-room", "m3-ticket", "d-identity", "d-space", "d-notify")
PATHS = ("/api/m1/v1/rooms", "/api/m1/v2/room-blocks:block", "/api/m2/v1/room-bookings", "/api/m2/v2/room-bookings",
         "/api/m3/v1/tickets", "/api/d/identity/v1/me", "/api/d/space/v1/rooms",
         "/api/d/space/v2/rooms", "/api/d/notify/v1/inbox")


class GatewayRecoveryTest(unittest.TestCase):
    @classmethod
    def docker(cls, *args):
        return subprocess.check_output(["docker", *args], text=True,
                                       stderr=subprocess.PIPE, timeout=30).strip()

    @classmethod
    def setUpClass(cls):
        cls.image = os.getenv("WEB_DNS_IMAGE", "csp-test-web:latest")
        cls.prefix = "csp-recovery-" + uuid.uuid4().hex[:10]
        cls.network, cls.gateway, cls.backend = (cls.prefix + x for x in ("-net", "-web", "-app"))
        cls.folder = tempfile.TemporaryDirectory(prefix=cls.prefix, dir=os.getenv("TMPDIR", "/tmp"))
        cls.names = []
        cls.addClassCleanup(cls.cleanup)
        cls.docker("network", "create", cls.network)
        # 仅缩短夹具读超时，不修改实际配置；真实502/504处理仍来自被测配置。
        cls.config = Path(cls.folder.name) / "gateway.conf"
        cls.config.write_text((ROOT / "infra/docker/web/nginx.conf").read_text()
                              .replace("proxy_read_timeout    30s;", "proxy_read_timeout    200ms;"))
        cls.docker("run", "-d", "--pull=never", "--name", cls.backend,
                   "--network", cls.network, *sum((["--network-alias", n] for n in SERVICES), []),
                   "--entrypoint", "/bin/sh", cls.image, "-c", "sleep 180")
        cls.names.append(cls.backend)
        cls.docker("run", "-d", "--pull=never", "--name", cls.gateway, "--network", cls.network,
                   "--mount", "type=bind,src=" + str(cls.config) +
                   ",dst=/etc/nginx/conf.d/default.conf,readonly", cls.image)
        cls.names.append(cls.gateway)
        deadline = time.monotonic() + 6
        while time.monotonic() < deadline:
            try:
                if cls.docker("exec", cls.gateway, "curl", "-fsS", "http://127.0.0.1/healthz") == "ok":
                    return
            except subprocess.CalledProcessError:
                pass
            time.sleep(.2)
        raise AssertionError("真实网关未在启动期限内就绪")

    @classmethod
    def cleanup(cls):
        for name in reversed(cls.names):
            subprocess.run(["docker", "rm", "-f", name], capture_output=True)
        subprocess.run(["docker", "network", "rm", cls.network], capture_output=True)
        cls.folder.cleanup()

    def request(self, path, *args):
        value = self.docker("exec", self.gateway, "curl", "-sS", "--max-time", "3",
                            "-D", "/tmp/recovery-headers", "-w", "\n%{http_code}",
                            *args, "http://127.0.0.1" + path)
        body, status = value.rsplit("\n", 1)
        raw = self.docker("exec", self.gateway, "cat", "/tmp/recovery-headers")
        headers = dict(line.lower().split(": ", 1) for line in raw.splitlines() if ": " in line)
        return body, int(status), headers

    def test_req_p_014_refusal_timeout_recovery_and_business_errors(self):
        failures = []
        for path in PATHS:
            body, status, headers = self.request(path)
            self.assertEqual(502, status)
            try:
                payload = json.loads(body)
                self.assertEqual("BACKEND_UNAVAILABLE", payload["code"])
                self.assertEqual({"code", "message", "traceId", "details"}, set(payload))
                self.assertEqual("application/json", headers["content-type"])
                self.assertEqual(payload["traceId"], headers["x-request-id"])
                self.assertEqual("5", headers["retry-after"])
            except (ValueError, KeyError, AssertionError) as error:
                failures.append(str(error))
        self.assertFalse(failures, "拒绝连接必须返回JSON：" + repr(failures))
        # 在同一容器启动真实Nginx；网关不重启，地址和路由均保留。
        config = Path(self.folder.name) / "backend.conf"
        config.write_text('server { listen 8080; location / { default_type application/json; '
                          'return 200 \'{"uri":"$request_uri"}\'; } '
                          'location ~ /conflict$ { default_type application/json; '
                          'return 409 \'{"code":"CONFLICT","message":"业务冲突","traceId":"upstream","details":{}}\'; } '
                          'location ~ /unavailable$ { default_type application/json; '
                          'return 503 \'{"code":"BUSINESS_UNAVAILABLE","message":"业务暂停","traceId":"upstream","details":{}}\'; } '
                          'location ~ /slow$ { proxy_pass http://127.0.1:8090; } }\n')
        self.docker("cp", str(config), self.backend + ":/etc/nginx/conf.d/default.conf")
        self.docker("exec", "-d", self.backend, "nginx", "-g", "daemon off;")
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            body, status, _ = self.request(PATHS[0])
            if status == 200:
                break
            time.sleep(.2)
        self.assertEqual(200, status, "后台恢复后无需重启网关")
        for path in PATHS:
            body, status, _ = self.request(path + "?page=2&size=20", "-X", "POST",
                                           "-H", "Idempotency-Key: original-intent", "-d", '{"value":1}')
            self.assertEqual(200, status)
            self.assertEqual(path + "?page=2&size=20", json.loads(body)["uri"])
        for suffix, expected, code in (("conflict", 409, "CONFLICT"),
                                       ("unavailable", 503, "BUSINESS_UNAVAILABLE")):
            body, status, _ = self.request(PATHS[0] + "/" + suffix)
            self.assertEqual(expected, status)
            self.assertEqual(code, json.loads(body)["code"])
            self.assertEqual("upstream", json.loads(body)["traceId"])
        # busybox nc接受连接但不发送数据，触发真实网关读超时。
        self.docker("exec", "-d", self.backend, "/bin/sh", "-c", "sleep 20 | nc -l -p 8090")
        time.sleep(.2)
        body, status, headers = self.request(PATHS[0] + "/slow")
        self.assertEqual(504, status)
        self.assertEqual("BACKEND_TIMEOUT", json.loads(body)["code"])
        self.assertEqual(json.loads(body)["traceId"], headers["x-request-id"])
        body, status, _ = self.request("/api/not-registered")
        self.assertEqual(404, status)
        self.assertEqual("API_NOT_FOUND", json.loads(body)["code"])


if __name__ == "__main__":
    unittest.main()
