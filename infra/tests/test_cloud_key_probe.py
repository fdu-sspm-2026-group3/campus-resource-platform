"""REQ-P-014: non-root caller never opens UID10001 secrets; Docker sees readonly paths."""
from contextlib import redirect_stdout
import importlib
import io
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
IMAGE = "sha256:" + "a" * 64
KID = "12345678-1234-1234-1234-123456789abc"


class KeyProbeTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.folder = Path(self.temporary.name)
        private = self.folder / "test"
        private.mkdir(mode=0o700)
        self.directories = [private / "rsa", private / "receipts"]
        for directory in self.directories:
            directory.mkdir(mode=0o700)
        self.capture = self.folder / "calls.jsonl"
        self.fail = self.folder / "fail"
        self.bad = self.folder / "bad"
        self.container_file = self.folder / "container.json"
        self.container_file.write_text(json.dumps({
            "Image": IMAGE, "Config": {"Labels": {"com.docker.compose.project": "csp-test",
                                                   "com.docker.compose.service": "d-identity"}},
            "State": {"Running": True, "Health": {"Status": "healthy"}},
            "Mounts": [{"Type": "bind", "RW": False, "Source": str(directory), "Destination": target}
                       for directory, target in zip(self.directories,
                       ("/home/csp/.csp/identity", "/home/csp/.csp/identity-receipts"))]}))
        binary = self.folder / "bin"
        binary.mkdir(mode=0o700)
        docker = binary / "docker"
        docker.write_text("""#!/usr/bin/env python3
import json,os,sys
from pathlib import Path
args=sys.argv[1:]
with Path(os.environ['PROBE_CAPTURE']).open('a') as stream: stream.write(json.dumps(args)+'\\n')
if args[:2]==['image','inspect']:
    print(json.dumps([{'Id':args[2],'Os':'linux','Architecture':'amd64','Config':{
        'User':'csp','Env':['SERVICE_NAME=d-identity']}}]))
elif args[0]=='ps': print('c'*64)
elif args[0]=='inspect': print('['+Path(CONTAINER_PATH).read_text()+']')
elif args[0]=='run':
    if os.environ.get('PROBE_FAIL')=='yes': print('secret.fixture.must.not.echo',file=sys.stderr); sys.exit(7)
    if os.environ.get('PROBE_BAD')=='yes': print('secret.fixture.must.not.echo')
    else: print('KEY_READY 12345678-1234-1234-1234-123456789abc\\nRECEIPT_KEY_READY '+ 'b'*64)
else: sys.exit(9)
""")
        code = docker.read_text()
        code = code.replace("os.environ['PROBE_CAPTURE']", repr(str(self.capture)))
        code = code.replace("CONTAINER_PATH", repr(str(self.container_file)))
        code = code.replace("os.environ.get('PROBE_FAIL')=='yes'", "Path(" + repr(str(self.fail)) + ").exists()")
        code = code.replace("os.environ.get('PROBE_BAD')=='yes'", "Path(" + repr(str(self.bad)) + ").exists()")
        docker.write_text(code)
        docker.chmod(0o700)
        self.child = dict(os.environ, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                          PROBE_CAPTURE=str(self.capture), CLOUD_KEY_PROBE_IMAGE=IMAGE,
                          IDENTITY_KEY_DIRECTORY=str(self.directories[0]),
                          IDENTITY_RECEIPT_KEY_DIRECTORY=str(self.directories[1]))

    def tearDown(self):
        self.temporary.cleanup()

    def test_req_p_014_nonroot_key_directories_use_docker_without_stating_inner_files(self):
        config = importlib.import_module("cloud_config")
        original = config.secret_file
        def reject_inner(path, owner=None):
            if owner == 10001:
                raise AssertionError("nonroot must not stat or read the secret file")
            return original(path, owner)
        original_stat = Path.stat
        def owner_stat(path, *args, **kwargs):
            value = original_stat(path, *args, **kwargs)
            if path in self.directories:
                fields = list(value)
                fields[4] = 10001
                return os.stat_result(fields)
            return value
        with patch.dict(os.environ, self.child), patch.object(config.os, "getuid", return_value=10002), \
                patch.object(config, "secret_file", side_effect=reject_inner), patch.object(Path, "stat", owner_stat):
            result = config.key_directories("test")
        self.assertEqual(self.directories, result)
        calls = [json.loads(line) for line in self.capture.read_text().splitlines()]
        probe = next(call for call in calls if call[0] == "run")
        for option, value in (("--pull", "never"), ("--user", "10001:10001"), ("--network", "none"),
                              ("--cap-drop", "ALL"), ("--security-opt", "no-new-privileges")):
            self.assertEqual(value, probe[probe.index(option) + 1])
        self.assertIn("--read-only", probe)
        mounts = [probe[index + 1] for index, value in enumerate(probe) if value == "--mount"]
        self.assertEqual(2, len(mounts))
        self.assertTrue(all(value.endswith(",readonly") for value in mounts))
        self.assertNotIn("init", probe)

    def test_req_p_014_probe_errors_never_echo_secret_and_only_public_metadata_is_accepted(self):
        module = importlib.import_module("cloud_key_probe")
        for flag in (self.fail, self.bad):
            flag.touch()
            console = io.StringIO()
            with patch.dict(os.environ, self.child), redirect_stdout(console):
                with self.assertRaises(module.Failure):
                    module.probe(self.directories, "test")
            self.assertNotIn("secret.fixture", console.getvalue())
            flag.unlink()
        with patch.dict(os.environ, self.child):
            self.assertEqual({"kid": KID, "receiptFingerprint": "b" * 64},
                             module.probe(self.directories, "test"))

    def test_req_p_014_root_keeps_direct_secret_checks_and_does_not_start_docker(self):
        module = importlib.import_module("cloud_config")
        checked = []
        with patch.dict(os.environ, self.child), patch.object(module.os, "getuid", return_value=0), \
                patch.object(module, "secret_file", side_effect=lambda path, owner=None: checked.append((path, owner))):
            self.assertEqual(self.directories, module.key_directories("test"))
        self.assertEqual([(self.directories[0] / "signing.jwk", 10001),
                          (self.directories[1] / "mac.key", 10001)], checked)
        self.assertFalse(self.capture.exists())

    def test_req_p_014_default_running_image_requires_matching_readonly_secret_mounts(self):
        module = importlib.import_module("cloud_key_probe")
        child = dict(self.child)
        child.pop("CLOUD_KEY_PROBE_IMAGE")
        with patch.dict(os.environ, child, clear=True):
            self.assertEqual({"kid": KID, "receiptFingerprint": "b" * 64},
                             module.probe(self.directories, "test"))
            container = json.loads(self.container_file.read_text())
            container["Mounts"][0]["RW"] = True
            self.container_file.write_text(json.dumps(container))
            with self.assertRaisesRegex(module.Failure, "MOUNT_MISMATCH"):
                module.probe(self.directories, "test")

    def test_req_p_014_nonroot_directory_metadata_rejects_bad_owner_mode_symlink_and_checkout(self):
        module = importlib.import_module("cloud_key_probe")
        for path in (self.directories[0], ROOT, self.folder / "missing"):
            with self.subTest(path=path.name), self.assertRaises(Exception):
                module.directory_checked(path)
        linked = self.folder / "link"
        linked.symlink_to(self.directories[0])
        with self.assertRaises(module.Failure):
            module.directory_checked(linked)

if __name__ == "__main__":
    unittest.main()
