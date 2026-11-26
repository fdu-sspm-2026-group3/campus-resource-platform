"""REQ-P-014: registered user watches stop before deploy and update only after healthy same-SHA."""
import importlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "infra/tests"))
import test_cloud_safe_apply as cloud

SERVICES = ("m1-seat", "m2-room", "m3-ticket", "d-space")
NEXT = "b" * 40


class WatchDeployTest(unittest.TestCase):
    def setUp(self):
        self.fixture = cloud.CloudSafeApplyTest()
        self.fixture.setUp()
        self.state = self.fixture.state
        self.private = self.state / "test"
        self.private.mkdir(mode=0o700)
        self.home = self.fixture.folder / "home"
        units = self.home / ".config/systemd/user"
        units.mkdir(parents=True, mode=0o700)
        self.configs = {}
        for service in SERVICES:
            directory = self.private / service
            directory.mkdir(mode=0o700)
            credentials = directory / "credentials.json"
            credentials.write_text(json.dumps({"environment": "test", "service": service}))
            credentials.chmod(0o600)
            config = directory / "watch.json"
            config.write_text(json.dumps({
                "environment": "test", "service": service, "credentials_file": str(credentials),
                "token_file": str(directory / "token.json"), "token_env_file": str(self.private / "tokens.env"),
                "apply": True, "apply_mode": "cloud-test", "apply_commit": cloud.COMMIT,
                "state_dir": str(self.state), "cycles": 0}))
            config.chmod(0o600)
            self.configs[service] = config
            unit = units / ("csp-identity-watch-test-" + service + ".service")
            unit.write_text("[Service]\nExecStart=" + sys.executable + " -B " +
                            str(ROOT / "scripts/cloud-identity-watch.py") + " run --config " + str(config) + "\n")
            unit.chmod(0o600)
        self.manifest = self.private / "watch-deploy.json"
        self.manifest.write_text(json.dumps({"project": "csp-test",
                                            "configs": {key: str(value) for key, value in self.configs.items()}}))
        self.manifest.chmod(0o600)
        self.calls = self.fixture.folder / "systemctl.jsonl"
        binary = Path(self.fixture.child["PATH"].split(os.pathsep)[0]) / "systemctl"
        binary.write_text("#!/usr/bin/env python3\nimport json,sys\nfrom pathlib import Path\n"
                          "args=sys.argv[1:]\nwith Path(" + repr(str(self.calls)) +
                          ").open('a') as stream: stream.write(json.dumps(args)+'\\n')\n"
                          "if 'show' in args: print('inactive' if '--property=ActiveState' in args else " +
                          repr(str(units)) + "+'/'+args[2])\n")
        binary.chmod(0o700)
        self.child = self.fixture.child | {"HOME": str(self.home), "CLOUD_WATCH_DEPLOY_FILE": str(self.manifest)}
        self.previous = None

    def tearDown(self):
        self.fixture.tearDown()

    def context(self):
        return patch.dict(os.environ, self.child)

    def advance(self):
        items = json.loads(self.fixture.fixture.read_text())
        for item in items:
            item["Config"]["Env"][0] = "GIT_COMMIT_ID=" + NEXT
        self.fixture.fixture.write_text(json.dumps(items))

    def test_req_p_014_stop_precedes_deploy_lock_and_success_updates_registered_configs_then_restarts(self):
        module = importlib.import_module("cloud_watch_deploy")
        from cloud_lock import deployment_lock
        with self.context(), module.watch_deployment(self.state) as hook:
            calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
            self.assertEqual(4, sum("stop" in call for call in calls))
            with deployment_lock(self.state / "deploy.lock"):
                self.advance()
                hook.success(NEXT)
            self.assertEqual({NEXT}, {json.loads(path.read_text())["apply_commit"] for path in self.configs.values()})
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
        self.assertEqual(4, sum("restart" in call for call in calls))
        self.assertEqual(4, sum("reset-failed" in call for call in calls))
        for path in self.configs.values():
            self.assertEqual(0o600, path.stat().st_mode & 0o777)
            self.assertEqual(0, json.loads(path.read_text())["cycles"])

    def test_req_p_014_failure_restores_only_healthy_old_commit_and_never_changes_config(self):
        module = importlib.import_module("cloud_watch_deploy")
        original = {name: path.read_bytes() for name, path in self.configs.items()}
        with self.context():
            with self.assertRaisesRegex(RuntimeError, "build failed"):
                with module.watch_deployment(self.state):
                    raise RuntimeError("build failed")
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
        self.assertEqual(4, sum("restart" in call for call in calls))
        self.assertEqual(original, {name: path.read_bytes() for name, path in self.configs.items()})
        self.calls.unlink()
        with self.context(), self.assertRaisesRegex(RuntimeError, "build failed"):
            with module.watch_deployment(self.state):
                self.advance()
                raise RuntimeError("build failed")
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
        self.assertEqual(0, sum("restart" in call for call in calls))
        self.assertEqual(original, {name: path.read_bytes() for name, path in self.configs.items()})

    def test_req_p_014_unregistered_paths_wrong_project_and_changed_config_are_not_modified(self):
        module = importlib.import_module("cloud_watch_deploy")
        data = json.loads(self.manifest.read_text())
        for changed in (data | {"project": "csp-prod"}, data | {"configs": {}},
                        data | {"configs": dict(data["configs"], **{"m1-seat": str(ROOT / "AGENTS.md")})}):
            self.manifest.write_text(json.dumps(changed))
            with self.context(), self.assertRaises(Exception):
                with module.watch_deployment(self.state):
                    self.fail("invalid registration entered deployment")
            self.assertFalse(self.calls.exists())
        self.manifest.write_text(json.dumps(data))
        with self.context(), self.assertRaises(Exception):
            with module.watch_deployment(self.state) as hook:
                self.advance()
                config = self.configs["m1-seat"]
                config.write_text(config.read_text() + "\n")
                hook.success(NEXT)
        self.assertEqual({cloud.COMMIT}, {json.loads(path.read_text())["apply_commit"] for path in self.configs.values()})

    def test_req_p_014_partial_update_failure_restores_all_original_configs_and_keeps_new_stack_stopped(self):
        module = importlib.import_module("cloud_watch_deploy")
        original = {name: path.read_bytes() for name, path in self.configs.items()}
        write = module.write_json
        attempts = []
        def disk_failure(path, config):
            attempts.append(path)
            if len(attempts) == 2:
                raise OSError("private.fixture.disk-error")
            write(path, config)
        with self.context(), self.assertRaises(OSError):
            with module.watch_deployment(self.state) as hook:
                from cloud_lock import deployment_lock
                with deployment_lock(self.state / "deploy.lock"):
                    hook.before()
                    self.advance()
                    with patch.object(module, "write_json", side_effect=disk_failure):
                        hook.success(NEXT)
        self.assertEqual(original, {name: path.read_bytes() for name, path in self.configs.items()})
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
        self.assertEqual(0, sum("restart" in call for call in calls))

    def test_req_p_014_runtime_hook_stops_updates_and_recovers_without_production_hook(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("hook_runtime", ROOT / "scripts/cloud-runtime.py")
        runtime = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(runtime)
        child = dict(self.child, CLOUD_WEB_BIND="127.0.0.1")
        def build(args, environment, **kwargs):
            calls = [json.loads(line) for line in self.calls.read_text().splitlines()]
            self.assertEqual(4, sum("stop" in call for call in calls))
            self.assertEqual(0, sum("restart" in call for call in calls))
            from cloud_lock import deployment_lock
            with self.assertRaisesRegex(Exception, "CLOUD_DEPLOYMENT_BUSY"):
                with deployment_lock(self.state / "deploy.lock"):
                    self.fail("runtime build must hold the shared deployment lock")
            self.advance()
        environment = self.child | {"CLOUD": "1", "CLOUD_STATE_DIR": str(self.state)}
        with patch.dict(os.environ, environment), \
                patch.object(runtime, "configuration", return_value=(child, [], self.manifest)), \
                patch.object(runtime, "host_checked"), patch.object(runtime, "render", return_value={"services": {}}), \
                patch.object(runtime, "source_metadata", return_value={"GIT_COMMIT_ID": NEXT}), \
                patch.object(runtime, "run_build", side_effect=build), patch.object(runtime, "run", return_value=""):
            runtime.execute("deploy", "test")
        self.assertEqual({NEXT}, {json.loads(path.read_text())["apply_commit"] for path in self.configs.values()})
        self.assertEqual(4, sum("restart" in json.loads(line) for line in self.calls.read_text().splitlines()))


if __name__ == "__main__":
    unittest.main()
