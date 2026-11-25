"""REQ-P-020/023: classifications require executed SQL and content evidence."""
import importlib.util
from pathlib import Path
import unittest


def runner():
    spec = importlib.util.spec_from_file_location("scenarios", Path(__file__).with_name("scenarios.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ScenarioTest(unittest.TestCase):
    def test_req_p_020_noop_rejects_executed_scripts_or_modified_sequence(self):
        check = runner().noop_failures
        snapshot = {"tables": {"room": {"rows": 3, "digest": "same"}},
                    "sequences": {"room_id_seq": {"last_value": 3}},
                    "schemaDigest": "same", "history": [{"success": True}]}
        self.assertEqual([], check({"executed": 0, "pending": 0}, snapshot, snapshot))
        self.assertIn("MIGRATION_NOT_NOOP", check({"executed": 1, "pending": 0}, snapshot, snapshot))
        altered = {**snapshot, "sequences": {"room_id_seq": {"last_value": 4}}}
        self.assertIn("NOOP_CHANGED_SEQUENCES", check({"executed": 0, "pending": 0}, snapshot, altered))

    def test_req_p_023_seed_failure_detects_recreated_rule_and_restored_grant(self):
        check = runner().seed_failures
        before = {"tables": {"rules": {"rows": 21, "digest": "edited"}, "role_permission": {"rows": 30, "digest": "revoked"}}}
        after = {"tables": {"rules": {"rows": 22, "digest": "recreated"}, "role_permission": {"rows": 31, "digest": "restored"}}}
        failures = check(2, {"executed": 2, "pending": 0}, before, after)
        self.assertEqual(["SEED_CHANGED_TABLE:role_permission", "SEED_CHANGED_TABLE:rules"], failures)
        self.assertIn("SEEDS_NOT_REEXECUTED", check(2, {"executed": 0, "pending": 0}, before, before))


if __name__ == "__main__":
    unittest.main()
