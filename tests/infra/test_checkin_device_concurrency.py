"""REQ-M1-005: real parallel processes sharing the hash configuration."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class DeviceConcurrencyTest(unittest.TestCase):
    def test_req_m1_005_parallel_issuance_preserves_every_room(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            processes = []
            for room in range(1, 13):
                env = {**os.environ, "CHECKIN_ROOM_ID": str(room), "CHECKIN_OPERATION_ID": f"issue-{room}",
                       "CHECKIN_BEARER_FILE": str(path / f"device-{room}"),
                       "CHECKIN_HASHES_FILE": str(path / "hashes.json"),
                       "CHECKIN_STATE_FILE": str(path / f"state-{room}.json")}
                processes.append(subprocess.Popen([sys.executable, "-B", str(ROOT / "scripts/checkin-device.py"), "issue"],
                                                   env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE))
            for child in processes:
                _, error = child.communicate(timeout=10)
                self.assertEqual(child.returncode, 0, error)
            values = json.loads((path / "hashes.json").read_text())
            self.assertEqual(set(values), {str(room) for room in range(1, 13)})
            self.assertEqual(len(set(values.values())), 12)


if __name__ == "__main__":
    unittest.main()
