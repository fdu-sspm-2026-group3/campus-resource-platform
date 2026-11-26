"""REQ-P-014: real Compose merges; no container starts."""
import json
import os
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]
APPS = ("d-identity", "d-space", "d-notify", "m1-seat", "m2-room", "m3-ticket")
LOOPBACK = ".".join(("127", "0", "0", "1"))


def model(environment, **values):
    child = dict(os.environ, POSTGRES_DB_SUFFIX=environment, IMAGE_TAG="v1.2.3", **values)
    command = ["docker", "compose", "--env-file", str(ROOT / "infra/compose/.env.example"),
               "-p", "csp-" + environment]
    for name in ("base", environment, "cloud", "cloud-" + environment):
        command += ["-f", str(ROOT / ("infra/compose/docker-compose." + name + ".yml"))]
    result = subprocess.run(command + ["config", "--format", "json"], env=child,
                            capture_output=True, text=True, timeout=30)
    if result.returncode:
        raise AssertionError("cloud Compose cannot resolve: " + environment)
    return json.loads(result.stdout)


class CloudComposeTest(unittest.TestCase):
    def test_req_p_014_loopback_resources_and_isolation(self):
        seen = set()
        for environment in ("test", "prod"):
            config = model(environment)
            self.assertEqual("csp-" + environment, config["name"])
            self.assertEqual("csp-" + environment + "-pgdata", config["volumes"]["pgdata"]["name"])
            for name, service in config["services"].items():
                self.assertEqual(1, len(service["ports"]), name)
                port = service["ports"][0]
                self.assertEqual(LOOPBACK, port["host_ip"], name)
                self.assertNotIn(port["published"], seen)
                seen.add(port["published"])
                self.assertGreater(float(service["cpus"]), 0)
                self.assertGreater(service["pids_limit"], 0)
                self.assertGreater(int(service["mem_limit"]), 0)
                self.assertEqual({"max-file": "3", "max-size": "10m"}, service["logging"]["options"])
            for name in APPS:
                self.assertEqual(environment, config["services"][name]["environment"]["SPRING_PROFILES_ACTIVE"])

    def test_req_p_014_web_entrance_does_not_expose_backends(self):
        for environment in ("test", "prod"):
            config = model(environment, CLOUD_WEB_BIND="0.0.0.0")
            self.assertEqual("0.0.0.0", config["services"]["web"]["ports"][0]["host_ip"])
            for name in (*APPS, "postgres"):
                self.assertEqual(LOOPBACK, config["services"][name]["ports"][0]["host_ip"])

    def test_req_p_014_trusted_build_and_pg_sources_are_configurable(self):
        config = model("test", POSTGRES_IMAGE="registry.example/csp/postgres:16",
                       MAVEN_IMAGE="registry.example/csp/maven:3.9",
                       JRE_IMAGE="registry.example/csp/jre:17",
                       NODE_IMAGE="registry.example/csp/node:20",
                       NGINX_IMAGE="registry.example/csp/nginx:1.27")
        self.assertEqual("registry.example/csp/postgres:16", config["services"]["postgres"]["image"])
        for name in APPS:
            self.assertEqual("registry.example/csp/jre:17", config["services"][name]["build"]["args"]["JRE_IMAGE"])
        self.assertEqual("registry.example/csp/nginx:1.27", config["services"]["web"]["build"]["args"]["NGINX_IMAGE"])
        for name in (*APPS, "web"):
            self.assertNotIn("build", model("prod")["services"][name])

    def test_req_p_014_download_failure_is_not_hidden_in_builds(self):
        java = (ROOT / "infra/docker/service.Dockerfile").read_text()
        web = (ROOT / "infra/docker/web.Dockerfile").read_text()
        self.assertNotIn("|| true", java)
        self.assertNotIn("|| npm install", web)


if __name__ == "__main__":
    unittest.main()
