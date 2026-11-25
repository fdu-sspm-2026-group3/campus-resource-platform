"""REQ-M1-005: execute the actual offline CLI, never mock its filesystem."""
import hashlib
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class CheckinDeviceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.folder = Path(self.temp.name)
        self.env = {**os.environ, "CHECKIN_ROOM_ID": "7",
                    "CHECKIN_OPERATION_ID": "issue-7",
                    "CHECKIN_BEARER_FILE": str(self.folder / "device"),
                    "CHECKIN_HASHES_FILE": str(self.folder / "hashes.json"),
                    "CHECKIN_STATE_FILE": str(self.folder / "state.json")}
        self.hashes = self.folder / "hashes.json"
        self.hashes.write_text(json.dumps({"8": "a" * 64}))
        self.hashes.chmod(0o600)

    def tearDown(self):
        self.temp.cleanup()

    def run_cli(self, action, ok=True, **changes):
        result = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/checkin-device.py"), action],
                                env={**self.env, **changes}, text=True, capture_output=True)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        return result

    def test_req_m1_005_issue_entropy_private_files_preserve_other_rooms_and_no_console_secret(self):
        result = self.run_cli("issue")
        token = (self.folder / "device").read_text().strip()
        self.assertGreaterEqual(len(bytes.fromhex(token)), 32)
        self.assertNotIn(token, result.stdout + result.stderr)
        self.assertEqual(json.loads(self.hashes.read_text()),
                         {"8": "a" * 64, "7": hashlib.sha256(token.encode()).hexdigest()})
        for path in self.folder.iterdir():
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
        before = {p.name: p.read_bytes() for p in self.folder.iterdir()}
        self.run_cli("issue")
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.folder.iterdir()})

    def test_req_m1_005_rotate_revoke_replay_does_not_undo_later_rotation(self):
        self.run_cli("issue")
        old = (self.folder / "device").read_bytes()
        self.run_cli("rotate", CHECKIN_OPERATION_ID="rotate-7")
        rotated = (self.folder / "device").read_bytes()
        self.assertNotEqual(old, rotated)
        self.run_cli("rotate", CHECKIN_OPERATION_ID="rotate-7")
        self.assertEqual(rotated, (self.folder / "device").read_bytes())
        self.run_cli("revoke", CHECKIN_OPERATION_ID="revoke-7")
        self.run_cli("revoke", CHECKIN_OPERATION_ID="revoke-7")
        self.assertEqual(json.loads(self.hashes.read_text()), {"8": "a" * 64})
        self.assertFalse((self.folder / "device").exists())
        self.run_cli("issue", CHECKIN_OPERATION_ID="reissue-7")
        new = (self.folder / "device").read_bytes()
        self.run_cli("revoke", CHECKIN_OPERATION_ID="revoke-7")
        self.assertEqual(new, (self.folder / "device").read_bytes())
        self.run_cli("rotate", ok=False, CHECKIN_OPERATION_ID="issue-7")

    def test_req_m1_005_refuse_unrestricted_symlink_hardlink_repo_and_colliding_files(self):
        token = self.folder / "device"
        token.write_text("sensitive-marker")
        token.chmod(0o644)
        self.run_cli("issue", ok=False)
        token.unlink()
        token.symlink_to(self.hashes)
        self.run_cli("issue", ok=False)
        token.unlink()
        os.link(self.hashes, token)
        self.run_cli("issue", ok=False)
        token.unlink()
        self.run_cli("issue", ok=False, CHECKIN_BEARER_FILE=str(ROOT / "should-not-exist"))
        self.run_cli("issue", ok=False, CHECKIN_BEARER_FILE=str(self.hashes))
        self.folder.chmod(0o755)
        self.run_cli("issue", ok=False)
        self.assertEqual(json.loads(self.hashes.read_text()), {"8": "a" * 64})

    def test_req_m1_005_invalid_config_and_missing_operation_leave_files_untouched(self):
        for config in [{"8": "BAD"}, {"8": "a" * 64, "9": "a" * 64}, {"0": "a" * 64}]:
            self.hashes.write_text(json.dumps(config))
            before = self.hashes.read_bytes()
            result = self.run_cli("issue", ok=False)
            self.assertEqual(self.hashes.read_bytes(), before)
            self.assertFalse((self.folder / "device").exists())
            self.assertNotIn("Traceback", result.stderr)
        self.run_cli("issue", ok=False, CHECKIN_OPERATION_ID="")
        self.run_cli("rotate", ok=False, CHECKIN_ROOM_ID="0")

    def test_req_m1_005_completed_journal_replay_clears_crash_reservation(self):
        self.run_cli("issue")
        # Durable state after journal fsync but before clearing the configuration lock.
        lock = self.folder / "hashes.json.lock"
        lock.write_text(json.dumps([self.env["CHECKIN_STATE_FILE"], "issue-7", "issue", "7"]))
        original = (self.folder / "device").read_bytes()
        self.run_cli("issue")
        self.assertEqual(original, (self.folder / "device").read_bytes())
        self.run_cli("issue", CHECKIN_ROOM_ID="9", CHECKIN_OPERATION_ID="issue-9",
                     CHECKIN_BEARER_FILE=str(self.folder / "device-9"),
                     CHECKIN_STATE_FILE=str(self.folder / "state-9.json"))
        self.assertEqual(set(json.loads(self.hashes.read_text())), {"7", "8", "9"})


if __name__ == "__main__":
    unittest.main()
