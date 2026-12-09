"""Run the full coordinator with real Git/Compose, CI transport fixtures and intercepted Docker mutations."""
import copy
import hashlib
import importlib
import io
import json
import os
from pathlib import Path
import shutil
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile
import test_production_entrypoints as entries
import test_production_artifact as artifacts

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))


class FlowTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("production")
        self.fixture = entries.ProductionEntrypointTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.tearDown)
        self.transport = artifacts.ArtifactTest()
        self.transport.setUp()
        self.addCleanup(self.transport.fixture.tearDown)
        root = self.fixture.repo
        git = lambda *args: __import__("subprocess").check_output(["git", *args], cwd=root, text=True).strip()
        git("remote", "add", "origin", "https://github.com/fdu-sspm-2026-group3/campus-resource-platform.git")
        commit = git("rev-parse", "HEAD")
        self.data = copy.deepcopy(self.transport.data)
        self.data["commit"] = commit
        self.transport.run["head_sha"] = commit
        self.transport.artifact["workflow_run"]["head_sha"] = commit
        self.transport.data = self.data
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, "w") as bundle:
            bundle.writestr("release-manifest.json", json.dumps(self.data))
        self.transport.archive = archive.getvalue()
        self.transport.artifact["digest"] = "sha256:" + hashlib.sha256(self.transport.archive).hexdigest()
        self.reviewers = True
        def request(path, binary=False):
            if path.endswith("/environments/production"):
                return {"protection_rules": [{"type": "required_reviewers", "reviewers": [{"id": 7}]}]
                            if self.reviewers else []}
            return self.transport.request(path, binary)
        self.api = SimpleNamespace(token="fixture-private-token", request=request)
        env_file = root / "infra/compose/.env.prod"
        env_file.write_text((root / "infra/compose/.env.example").read_text().replace(
            "POSTGRES_DB_SUFFIX=dev", "POSTGRES_DB_SUFFIX=prod"))
        images = {reference: {"RepoDigests": [reference], "Config": {"Labels": {
            "org.opencontainers.image.source": "https://github.com/" + self.data["repository"],
            "org.opencontainers.image.revision": commit, "org.opencontainers.image.version": "v1.2.3"}}}
            for reference in self.data["images"].values()}
        self.registry = self.fixture.folder / "registry.json"
        self.registry.write_text(json.dumps(images))
        real_docker = shutil.which("docker")
        self.assertIsNotNone(real_docker)
        stub = self.fixture.folder / "bin/docker"
        stub.write_text("""#!/usr/bin/env python3
import json,os,stat,subprocess,sys
from pathlib import Path
args=sys.argv[1:]
record={'args':args}
if args[0]=='compose' and 'config' in args:
    result=subprocess.run([os.environ['REAL_DOCKER'],*args],capture_output=True)
    sys.stdout.buffer.write(result.stdout)
    sys.exit(result.returncode)
if args[:2]==['image','inspect']:
    sys.stdout.write(json.dumps([json.loads(Path(os.environ['REGISTRY_FIXTURE']).read_text())[args[-1]]]))
if args[0]=='login':
    record['passwordMatched']=sys.stdin.read()=='fixture-private-token'
if args[0]=='compose' and 'up' in args:
    path=Path(args[args.index('-f')+1])
    model=json.loads(path.read_text())
    record['private']=stat.S_IMODE(path.stat().st_mode)==0o600
    record['images']={name:row['image'] for name,row in model['services'].items() if name!='postgres'}
    env=model['services']['m1-seat']['environment']
    record['configAuditMatch']=env.get('M1_CHECKIN_CONFIG_TOKEN')==env.get('D_IDENTITY_AUDIT_TOKEN')
with Path(os.environ['CAPTURE_DOCKER']).open('a') as stream: stream.write(json.dumps(record)+'\\n')
""")
        stub.chmod(0o700)
        env = dict(self.fixture.env, REAL_DOCKER=real_docker, REGISTRY_FIXTURE=str(self.registry),
                   RELEASE_APPROVED="yes", VERSION="v1.2.3", RELEASE_RUN_ID="123", GITHUB_ACTIONS="true",
                   RELEASE_REGISTRY_USER="fixture-user", RELEASE_ENV_FILE=str(env_file),
                   RELEASE_COMPOSE_FILES="-f " + str(root / "infra/compose/docker-compose.base.yml")
                   + " -f " + str(root / "infra/compose/docker-compose.prod.yml"))
        self.environment = patch.dict(os.environ, env)
        self.environment.start()
        self.addCleanup(self.environment.stop)
        self.location = patch.object(self.mod, "ROOT", root)
        self.location.start()
        self.addCleanup(self.location.stop)

    def calls(self):
        return [json.loads(line) for line in self.fixture.capture.read_text().splitlines()] if self.fixture.capture.exists() else []

    def execute(self, operation, services=None, extra=()):
        self.mod.execute(operation, services, extra_env_files=extra, api=self.api,
                         refresh_source=lambda root, version: None)

    def test_req_p_032_full_release_verifies_all_images_before_a_private_no_build_start(self):
        self.execute("up")
        calls = self.calls()
        self.assertTrue(all(row.get("passwordMatched", True) for row in calls))
        pull = [row for row in calls if row["args"][0] == "pull"]
        self.assertEqual(8, len(pull))
        started = [row for row in calls if "up" in row["args"]]
        self.assertEqual(1, len(started))
        self.assertTrue(started[0]["private"])
        self.assertEqual(self.data["images"], started[0]["images"])
        self.assertIn("--no-build", started[0]["args"])
        self.assertIn("never", started[0]["args"])
        self.assertFalse(any(row["args"][0] == "build" for row in calls))

    def test_req_p_032_token_refresh_recreates_only_one_verified_consumer(self):
        self.execute("restart", ["m1-seat"], [self.fixture.tokens])
        calls = self.calls()
        self.assertEqual(1, len([row for row in calls if row["args"][0] == "pull"]))
        started = [row for row in calls if "up" in row["args"]]
        self.assertEqual(1, len(started))
        self.assertEqual("m1-seat", started[0]["args"][-1])
        self.assertIn("--no-deps", started[0]["args"])
        self.assertIn("--force-recreate", started[0]["args"])
        self.assertTrue(started[0]["configAuditMatch"])

    def test_req_p_032_migration_uses_verified_application_startup_instead_of_unchecked_exec(self):
        self.execute("migrate")
        calls = self.calls()
        self.assertEqual(7, len([row for row in calls if row["args"][0] == "pull"]))
        started = [row for row in calls if "up" in row["args"]]
        self.assertEqual(1, len(started))
        self.assertIn("--force-recreate", started[0]["args"])
        self.assertEqual(list(self.data["images"]), started[0]["args"][-7:])
        self.assertFalse(any("exec" in row["args"] for row in calls))

    def test_req_p_032_approved_shutdown_is_offline_and_preserves_volumes(self):
        self.execute("down")
        calls = self.calls()
        self.assertEqual(1, len(calls))
        self.assertEqual("down", calls[0]["args"][-1])
        self.assertNotIn("-v", calls[0]["args"])
        self.assertNotIn("--volumes", calls[0]["args"])
        self.assertEqual([], self.transport.calls)

    def test_req_p_032_ci_cannot_deploy_if_the_environment_has_no_required_reviewers(self):
        self.reviewers = False
        with self.assertRaisesRegex(self.mod.ReleaseError, "PRODUCTION_REVIEWERS_NOT_CONFIGURED"):
            self.execute("up")
        self.assertEqual([], self.calls())

    def test_req_p_032_bad_registry_image_prevents_any_container_start(self):
        images = json.loads(self.registry.read_text())
        images[self.data["images"]["m1-seat"]]["Config"]["Labels"]["org.opencontainers.image.revision"] = "wrong"
        self.registry.write_text(json.dumps(images))
        with self.assertRaises(self.mod.ReleaseError):
            self.execute("restart", ["m1-seat"])
        self.assertFalse(any("up" in row["args"] for row in self.calls()))

    def test_req_p_032_reviewed_manifest_digest_mismatch_prevents_docker_mutations(self):
        with patch.dict(os.environ, RELEASE_MANIFEST_SHA256="sha256:" + "0" * 64):
            with self.assertRaisesRegex(self.mod.ReleaseError, "REVIEWED_RELEASE_MANIFEST_MISMATCH"):
                self.execute("up")
        self.assertEqual([], self.calls())

    def test_req_p_032_matching_reviewed_manifest_digest_allows_the_original_release(self):
        raw = json.dumps(self.data, sort_keys=True, separators=(",", ":")).encode()
        digest = "sha256:" + hashlib.sha256(raw).hexdigest()
        with patch.dict(os.environ, RELEASE_MANIFEST_SHA256=digest):
            self.execute("up")
        self.assertEqual(1, len([row for row in self.calls() if "up" in row["args"]]))


if __name__ == "__main__":
    unittest.main()
