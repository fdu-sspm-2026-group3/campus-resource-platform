"""在一次性仓库执行真实 Make 和运维入口，不访问实际运行环境。"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class ProductionEntrypointTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.folder = Path(self.temporary.name)
        self.repo = self.folder / "repo"
        self.repo.mkdir()
        for name in ("Makefile", ".gitignore"):
            shutil.copy2(ROOT / name, self.repo / name)
        shutil.copytree(ROOT / "scripts", self.repo / "scripts")
        # 一次性运维仓库保留同一套 Make 依赖，不替换部署实现。
        for relative in ("services/d-space/space-tools.mk",
                         "web/src/admin/operations/behavior-tools.mk",
                         "web/src/admin/operations/reservations-tools.mk",
                         "tests/web/navigation-tools.mk",
                         "tests/infra/closeout-tools.mk",
                         "tests/infra/integration-tools.mk",
                         "tests/e2e/seat_closeout_tools.mk",
                         "tests/e2e/seat_prepare_tools.mk",
                         "tests/e2e/approval-tools.mk",
                         "tests/e2e/migration-acceptance.mk",
                         "tests/e2e/checkin_device_http.mk",
                         "services/d-notify/notify-acceptance.mk"):
            target = self.repo / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / relative, target)
        compose = self.repo / "infra/compose"
        compose.mkdir(parents=True)
        for path in (ROOT / "infra/compose").glob("docker-compose*.yml"):
            shutil.copy2(path, compose / path.name)
        shutil.copy2(ROOT / "infra/compose/.env.example", compose / ".env.example")
        subprocess.run(["git", "init", "-b", "main"], cwd=self.repo, capture_output=True, check=True)
        for key, value in (("user.name", "Release Fixture"), ("user.email", "fixture@example.invalid"),
                           ("commit.gpgsign", "false")):
            subprocess.run(["git", "config", key, value], cwd=self.repo, check=True)
        subprocess.run(["git", "add", "."], cwd=self.repo, check=True)
        subprocess.run(["git", "commit", "-m", "fixture"], cwd=self.repo, capture_output=True, check=True)
        subprocess.run(["git", "update-ref", "refs/remotes/origin/main", "HEAD"], cwd=self.repo, check=True)
        subprocess.run(["git", "tag", "v1.2.3"], cwd=self.repo, check=True)
        self.capture = self.folder / "docker.jsonl"
        binary = self.folder / "bin"
        binary.mkdir()
        docker = binary / "docker"
        docker.write_text("#!/usr/bin/env python3\nimport json,os,sys\nfrom pathlib import Path\n"
                          "with Path(os.environ['CAPTURE_DOCKER']).open('a') as f: f.write(json.dumps(sys.argv[1:])+'\\n')\n")
        docker.chmod(0o700)
        for name, command in (("sleep", "exit 0"), ("curl", "printf '{}'")):
            path = binary / name
            path.write_text("#!/bin/sh\n" + command + "\n")
            path.chmod(0o700)
        self.env = dict(os.environ, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                        CAPTURE_DOCKER=str(self.capture), GIT_TERMINAL_PROMPT="0", GCM_INTERACTIVE="never")
        # 模拟新终端调用，不继承测试执行器的递归 Make 配置。
        for key in ("GITHUB_TOKEN", "GH_TOKEN", "RELEASE_RUN_ID", "VERSION", "APPROVED",
                    "MAKEFLAGS", "MFLAGS", "MAKELEVEL", "COMPOSE_FILES", "ENV_FILE", "ENV"):
            self.env.pop(key, None)
        self.tokens = self.folder / "tokens.env"
        self.tokens.write_text("D_IDENTITY_AUDIT_TOKEN=a.b.c\nM1_CHECKIN_CONFIG_TOKEN=a.b.c\n"
                               "D_NOTIFY_M1_TOKEN=a.b.c\n")
        self.tokens.chmod(0o600)

    def tearDown(self):
        self.temporary.cleanup()

    def make(self, *arguments):
        return subprocess.run(["make", "--no-print-directory", *arguments], cwd=self.repo, env=self.env,
                              capture_output=True, text=True, timeout=15)

    def test_req_p_032_every_production_mutation_requires_approval_before_docker(self):
        for target in ("up", "up-min", "up-db", "restart", "down", "migrate", "rollback"):
            with self.subTest(target=target):
                self.capture.unlink(missing_ok=True)
                result = self.make(target, "ENV=prod", "APPROVED=", "VERSION=v1.2.3")
                self.assertNotEqual(0, result.returncode)
                self.assertIn("PRODUCTION_APPROVAL_REQUIRED", result.stdout + result.stderr)
                self.assertFalse(self.capture.exists())

    def test_req_p_032_approval_alone_cannot_start_without_a_verified_release(self):
        for target in ("up", "up-min", "restart"):
            with self.subTest(target=target):
                self.capture.unlink(missing_ok=True)
                result = self.make(target, "ENV=prod", "APPROVED=yes", "VERSION=")
                self.assertNotEqual(0, result.returncode)
                self.assertIn("RELEASE_VERSION_REQUIRED", result.stdout + result.stderr)
                self.assertFalse(self.capture.exists())

    def test_req_p_032_token_apply_also_requires_verified_release(self):
        result = self.make("identity-apply-token", "ENV=prod", "APPROVED=yes", "VERSION=",
                           "IDENTITY_SERVICE=m1-seat", "IDENTITY_TOKEN_ENV_FILE=" + str(self.tokens))
        self.assertNotEqual(0, result.returncode)
        self.assertIn("RELEASE_VERSION_REQUIRED", result.stdout + result.stderr)
        self.assertFalse(self.capture.exists())

    def test_req_p_032_default_test_deployment_cannot_inherit_developer_compose_files(self):
        self.version_transport_fixture()
        result = self.make("deploy-test")
        self.assertEqual(0, result.returncode)
        calls = [json.loads(line) for line in self.capture.read_text().splitlines()]
        starts = [call for call in calls if "up" in call]
        self.assertTrue(starts)
        self.assertTrue(all("csp-test" in call for call in starts))
        self.assertTrue(all(any(path.endswith("docker-compose.test.yml") for path in call) for call in starts))
        self.assertFalse(any(any(path.endswith("docker-compose.dev.yml") for path in call) for call in starts))

    def test_req_p_032_recursive_deploy_preserves_an_explicit_target_environment_override(self):
        self.version_transport_fixture()
        override = self.folder / "runtime.json"
        override.write_text('{"services":{}}')
        self.env["COMPOSE_FILES"] = ("-f " + str(self.repo / "infra/compose/docker-compose.base.yml")
                                     + " -f " + str(self.repo / "infra/compose/docker-compose.test.yml")
                                     + " -f " + str(override))
        self.assertEqual(0, self.make("deploy-test").returncode)
        calls = [json.loads(line) for line in self.capture.read_text().splitlines()]
        self.assertTrue(all(str(override) in call for call in calls))
        self.assertFalse(any(any(path.endswith("docker-compose.dev.yml") for path in call) for call in calls))

    def version_transport_fixture(self):
        # 此处只验证 Compose 选择，真实版本拒绝由 test_deploy_version.py 覆盖。
        (self.repo / "scripts/check-deploy-version.py").write_text(
            "import sys\n"
            "assert sys.argv[1] == 'test'\n"
            "assert len(sys.argv[2]) == 40\n"
            "print('VERSION_TRANSPORT_FIXTURE')\n")

    def test_req_p_032_default_production_launcher_and_rollback_select_production_files(self):
        for target in ("deploy-prod", "rollback"):
            with self.subTest(target=target):
                result = self.make("-n", target, "APPROVED=yes", "VERSION=v1.2.3")
                self.assertEqual(0, result.returncode)
                self.assertIn("ENV=prod", result.stdout)
                self.assertIn("docker-compose.prod.yml", result.stdout)
                self.assertNotIn("docker-compose.dev.yml", result.stdout)
                self.assertFalse(self.capture.exists())

    def host_runner(self):
        for service in ("d-identity", "m1-seat"):
            (self.repo / "services" / service).mkdir(parents=True, exist_ok=True)
        capture = self.folder / "maven.json"
        binary = self.folder / "bin/mvn"
        binary.write_text("#!/usr/bin/env python3\nimport json,os,sys\nfrom pathlib import Path\n"
                          "Path(os.environ['CAPTURE_MAVEN']).write_text(json.dumps({"
                          "'port':os.environ.get('SERVER_PORT'),'profile':os.environ.get('SPRING_PROFILES_ACTIVE'),"
                          "'dbPort':os.environ.get('DB_PORT'),'dbName':os.environ.get('DB_NAME'),"
                          "'args':sys.argv[1:]}))\n")
        binary.chmod(0o700)
        self.env["CAPTURE_MAVEN"] = str(capture)
        return capture

    def test_req_p_032_host_runner_cannot_bypass_production_tag_images(self):
        capture = self.host_runner()
        result = self.make("run-svc", "ENV=prod", "SVC=d-identity", "APPROVED=yes")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("PRODUCTION_REQUIRES_TAG_IMAGES", result.stdout + result.stderr)
        self.assertFalse(capture.exists())

    def test_req_p_032_host_development_runner_uses_the_documented_environment_port_segment(self):
        capture = self.host_runner()
        for environment, prefix in (("dev", 18000), ("test", 28000)):
            for service, offset in (("d-identity", 84), ("m1-seat", 81)):
                with self.subTest(environment=environment, service=service):
                    self.assertEqual(0, self.make("run-svc", "ENV=" + environment, "SVC=" + service).returncode)
                    data = json.loads(capture.read_text())
                    self.assertEqual(str(prefix + offset), data["port"])
                    self.assertEqual(environment, data["profile"])
                    self.assertEqual("15432" if environment == "dev" else "25432", data["dbPort"])
                    self.assertEqual(("db_d_identity" if service == "d-identity" else "db_m1")
                                     + "_" + environment, data["dbName"])

    def test_req_p_032_host_runner_rejects_unregistered_service_before_maven(self):
        capture = self.host_runner()
        (self.repo / "services" / "unregistered").mkdir()
        result = self.make("run-svc", "ENV=dev", "SVC=unregistered")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("INVALID_SERVICE", result.stdout + result.stderr)
        self.assertFalse(capture.exists())

    def test_req_p_032_read_only_status_and_developer_build_flow_remain_available(self):
        self.assertEqual(0, self.make("ps", "ENV=prod").returncode)
        calls = [json.loads(line) for line in self.capture.read_text().splitlines()]
        self.assertTrue(all(call[-1] == "ps" for call in calls))
        self.capture.unlink()
        self.assertEqual(0, self.make("up", "ENV=dev").returncode)
        calls = [json.loads(line) for line in self.capture.read_text().splitlines()]
        self.assertTrue(any("up" in call and "--build" in call for call in calls))


if __name__ == "__main__":
    unittest.main()
