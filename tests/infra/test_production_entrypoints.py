"""Execute actual Make/operator scripts in disposable Git repos; Docker/curl never reach a live environment."""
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
        for key in ("GITHUB_TOKEN", "GH_TOKEN", "RELEASE_RUN_ID", "VERSION", "APPROVED"):
            self.env.pop(key, None)
        self.tokens = self.folder / "tokens.env"
        self.tokens.write_text("D_IDENTITY_AUDIT_TOKEN=a.b.c\nM1_CHECKIN_CONFIG_TOKEN=a.b.c\n")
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
