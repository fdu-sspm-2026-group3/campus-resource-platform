"""REQ-P-014: real Compose parses a runtime snapshot; Docker transport is isolated."""
import copy
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
COMMIT = "a" * 40
APPS = ("d-identity", "d-space", "d-notify", "m1-seat", "m2-room", "m3-ticket")


def containers():
    result = []
    for index, name in enumerate((*APPS, "postgres", "web"), 1):
        port = 28080 if name == "web" else 25432 if name == "postgres" else {
            "m1-seat": 28081, "m2-room": 28082, "m3-ticket": 28083,
            "d-identity": 28084, "d-space": 28085, "d-notify": 28086}[name]
        target = 80 if name == "web" else 5432 if name == "postgres" else 8080
        result.append({
            "Id": hex(index)[2:] * 64, "Image": "sha256:" + hex(index)[2:] * 64,
            "Name": "/csp-test-" + name + "-1", "Mounts": [],
            "State": {"Running": True, "Health": {"Status": "healthy"}},
            "Config": {"User": "csp", "WorkingDir": "/app", "Entrypoint": ["java", "-jar", "/app/app.jar"],
                       "Cmd": None, "Env": ["GIT_COMMIT_ID=" + COMMIT, "GIT_COMMIT_BRANCH=feature/runtime",
                                           "SERVER_PORT=8080", "SPRING_PROFILES_ACTIVE=test",
                                           "M1_M2_SERVICE_SUBJECT=old", "DB_PASSWORD=private.fixture.db"],
                       "Labels": {"com.docker.compose.project": "csp-test",
                                  "com.docker.compose.service": name, "com.docker.compose.container-number": "1"},
                       "Healthcheck": {"Test": ["CMD", "true"], "Interval": 10000000000,
                                       "Timeout": 3000000000, "Retries": 4, "StartPeriod": 1000000000}},
            "HostConfig": {"PortBindings": {str(target) + "/tcp": [{"HostIp": "127.0.0.1", "HostPort": str(port)}]},
                           "Memory": 536870912, "NanoCpus": 750000000, "PidsLimit": 256,
                           "ShmSize": 67108864, "Privileged": False, "RestartPolicy": {"Name": "unless-stopped"},
                           "LogConfig": {"Type": "json-file", "Config": {"max-size": "10m", "max-file": "3"}}},
            "NetworkSettings": {"Networks": {"csp-test_csp": {"Aliases": ["csp-test-" + name + "-1", name]}}}})
    return result


class CloudSafeApplyTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.folder = Path(self.temporary.name)
        self.state = self.folder / "state"
        self.state.mkdir(mode=0o700)
        private = self.folder / "test"
        private.mkdir(mode=0o700)
        self.tokens = private / "tokens.env"
        self.tokens.write_text("D_IDENTITY_AUDIT_TOKEN=new.fixture.token\nM1_CHECKIN_CONFIG_TOKEN=new.fixture.token\n"
                               "D_NOTIFY_M1_TOKEN=new.fixture.token\n")
        self.tokens.chmod(0o600)
        self.env_file = private / "cloud.env"
        self.env_file.write_text("M1_M2_SERVICE_SUBJECT=5\nM1_M3_SERVICE_SUBJECT=6\nM3_SUPERVISOR_USER_ID=3\n"
                                 "POSTGRES_PASSWORD=changed.password.must.not.apply\n")
        self.env_file.chmod(0o600)
        self.fixture = self.folder / "docker-state.json"
        self.fixture.write_text(json.dumps(containers()))
        self.capture = self.folder / "calls.jsonl"
        self.model = self.folder / "frozen.json"
        binary = self.folder / "bin"
        binary.mkdir(mode=0o700)
        docker = binary / "docker"
        docker.write_text("""#!/usr/bin/env python3
import json,os,sys
from pathlib import Path
args=sys.argv[1:]; path=Path(os.environ['DOCKER_FIXTURE']); items=json.loads(path.read_text())
with Path(os.environ['DOCKER_CAPTURE']).open('a') as stream: stream.write(json.dumps(args)+'\\n')
if args[0]=='ps': print('\\n'.join(x['Id'] for x in items))
elif args[0]=='inspect': print(json.dumps(items))
elif args[:2]==['image','inspect']: print(json.dumps([{'Id':args[2],'Architecture':'amd64','Os':'linux'}]))
elif args[:2]==['network','inspect']: print(json.dumps([{'Name':'csp-test_csp','Driver':'bridge','Labels':{'com.docker.compose.project':'csp-test'}}]))
elif args[0]=='exec':
    item=next(x for x in items if x['Id']==args[1]); values=dict(x.split('=',1) for x in item['Config']['Env'])
    print(json.dumps({'service':item['Config']['Labels']['com.docker.compose.service'],'git':{'commit':{'id':values['GIT_COMMIT_ID']}},'build':{'version':'fixture'}}))
elif args[0]=='compose':
    model=json.loads(Path(args[args.index('-f')+1]).read_text())
    Path(os.environ['DOCKER_MODEL']).write_text(json.dumps(model))
    if os.environ.get('DOCKER_FAIL')=='yes': print('private.fixture.failed',file=sys.stderr); sys.exit(7)
    selected=model['services']['m1-seat']; item=next(x for x in items if x['Config']['Labels']['com.docker.compose.service']=='m1-seat')
    item['Id']='f'*64; item['Config']['Env']=[k+'='+v for k,v in selected['environment'].items()]
    path.write_text(json.dumps(items))
else: sys.exit(9)
""")
        docker.chmod(0o700)
        self.child = dict(os.environ, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                          DOCKER_FIXTURE=str(self.fixture), DOCKER_CAPTURE=str(self.capture),
                          DOCKER_MODEL=str(self.model), CLOUD="1", ENV="test",
                          CLOUD_STATE_DIR=str(self.state), CLOUD_APPLY_COMMIT=COMMIT,
                          CLOUD_ENV_FILE=str(self.env_file), IDENTITY_TOKEN_ENV_FILE=str(self.tokens),
                          IDENTITY_SERVICE="m1-seat")
        for key in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL"):
            self.child.pop(key, None)

    def tearDown(self):
        self.temporary.cleanup()

    def invoke(self, **changes):
        return subprocess.run(["make", "-f", "Makefile", "-f", "scripts/cloud-tools.mk", "cloud-identity-apply",
                               "PYTHON=" + sys.executable], env=dict(self.child, **changes), cwd=ROOT,
                              capture_output=True, text=True, timeout=10)

    def test_req_p_014_same_commit_uses_runtime_image_env_and_real_compose_without_build_or_pull(self):
        result = self.invoke()
        self.assertEqual(0, result.returncode, result.stderr)
        model = json.loads(self.model.read_text())
        selected = model["services"]["m1-seat"]
        self.assertEqual("sha256:" + "4" * 64, selected["image"])
        self.assertNotIn("build", selected)
        self.assertEqual(COMMIT, selected["environment"]["GIT_COMMIT_ID"])
        self.assertEqual("feature/runtime", selected["environment"]["GIT_COMMIT_BRANCH"])
        self.assertEqual("5", selected["environment"]["M1_M2_SERVICE_SUBJECT"])
        self.assertEqual("6", selected["environment"]["M1_M3_SERVICE_SUBJECT"])
        self.assertEqual("private.fixture.db", selected["environment"]["DB_PASSWORD"])
        self.assertEqual({"new.fixture.token"}, {selected["environment"][name] for name in
                         ("D_IDENTITY_AUDIT_TOKEN", "M1_CHECKIN_CONFIG_TOKEN", "D_NOTIFY_M1_TOKEN")})
        self.assertEqual("127.0.0.1", selected["ports"][0]["host_ip"])
        calls = [json.loads(line) for line in self.capture.read_text().splitlines()]
        up = next(call for call in calls if "up" in call)
        self.assertIn("--no-build", up)
        self.assertEqual("never", up[up.index("--pull") + 1])
        self.assertNotIn("--build", up)
        self.assertEqual("m1-seat", up[-1])
        self.assertNotIn("fixture", result.stdout + result.stderr)
        config = subprocess.run(["docker", "compose", "-f", str(self.model), "config", "--format", "json"],
                                cwd=ROOT, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, config.returncode, config.stderr)
        self.assertEqual("sha256:" + "4" * 64, json.loads(config.stdout)["services"]["m1-seat"]["image"])

    def test_req_p_014_mismatch_unhealthy_unsafe_binding_and_unknown_features_fail_before_mutation(self):
        for key in ("commit", "health", "port", "privileged"):
            items = containers()
            if key == "commit": items[1]["Config"]["Env"][0] = "GIT_COMMIT_ID=" + "b" * 40
            if key == "health": items[1]["State"]["Health"]["Status"] = "unhealthy"
            if key == "port": items[3]["HostConfig"]["PortBindings"]["8080/tcp"][0]["HostIp"] = "0.0.0.0"
            if key == "privileged": items[3]["HostConfig"]["Privileged"] = True
            self.fixture.write_text(json.dumps(items))
            self.capture.unlink(missing_ok=True)
            with self.subTest(kind=key):
                result = self.invoke()
                self.assertNotEqual(0, result.returncode)
                self.assertFalse(self.model.exists())
                calls = self.capture.read_text() if self.capture.exists() else ""
                self.assertNotIn('"up"', calls)

    def test_req_p_014_shared_deployment_lock_blocks_apply_and_release_allows_retry(self):
        module = importlib.import_module("cloud_lock")
        with module.deployment_lock(self.state / "deploy.lock"):
            result = self.invoke()
            self.assertNotEqual(0, result.returncode)
            self.assertIn("CLOUD_DEPLOYMENT_BUSY", result.stderr)
            self.assertFalse(self.capture.exists())
        self.assertEqual(0, self.invoke().returncode)

    def test_req_p_014_prod_and_failure_keep_private_output_and_do_not_claim_applied(self):
        result = self.invoke(ENV="prod")
        self.assertNotEqual(0, result.returncode)
        self.assertFalse(self.capture.exists())
        result = self.invoke(DOCKER_FAIL="yes")
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("private.fixture.failed", result.stderr + result.stdout)
        self.assertNotIn("CLOUD_IDENTITY_APPLIED", result.stdout)


if __name__ == "__main__":
    unittest.main()
