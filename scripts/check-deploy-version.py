"""Verify the deployed services report the expected checkout (REQ-P-015)."""

import argparse
import http.client
import json
import re

SERVICE_OFFSETS = {
    "m1-seat": 81, "m2-room": 82, "m3-ticket": 83,
    "d-identity": 84, "d-space": 85, "d-notify": 86,
}
ENV_PORTS = {"dev": 18000, "test": 28000, "prod": 38000}


def verify(ports, expected_commit):
    failed = False
    for service, port in ports.items():
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
        try:
            connection.request("GET", "/actuator/info")
            response = connection.getresponse()
            if response.status != 200:
                raise ValueError(f"/actuator/info HTTP {response.status}")
            payload = json.loads(response.read(65536))
            commit = payload["git"]["commit"]["id"]
            version = payload["build"]["version"]
            if payload["service"] != service:
                raise ValueError("服务名与预期不符")
            if not isinstance(version, str) or not version.strip():
                raise ValueError("build.version 为空")
            if commit != expected_commit:
                actual = commit if isinstance(commit, str) and re.fullmatch("[0-9a-f]{7,64}", commit) else "缺失或无效"
                raise ValueError(f"运行提交号不符：预期 {expected_commit}，实际 {actual}")
            print(f"[PASS] {service} {version} {commit}")
        except (OSError, http.client.HTTPException, KeyError, TypeError, ValueError) as error:
            print(f"[FAIL] {service}（端口 {port}）：{error}")
            failed = True
        finally:
            connection.close()
    return int(failed)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("environment", choices=ENV_PORTS)
    parser.add_argument("commit")
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-f]{40}|[0-9a-f]{64}", args.commit):
        parser.error("需要完整 Git 提交号")
    base = ENV_PORTS[args.environment]
    return verify({service: base + offset for service, offset in SERVICE_OFFSETS.items()}, args.commit)


if __name__ == "__main__":
    raise SystemExit(main())
