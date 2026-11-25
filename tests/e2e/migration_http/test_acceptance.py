"""REQ-P-020/022/023: runner safety and evidence must fail closed."""
import importlib.util
from pathlib import Path
import tempfile
import unittest


MODULE = Path(__file__).with_name("acceptance.py")


def load_runner():
    spec = importlib.util.spec_from_file_location("migration_acceptance", MODULE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class AcceptanceTest(unittest.TestCase):
    def test_req_p_020_rejects_shared_or_production_projects(self):
        runner = load_runner()
        for name in ("csp-prod", "csp-test", "csp-dev", "csp-migration-test-prod"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                runner.validate_project(name)
        runner.validate_project("csp-migration-test-012345abcdef-empty")

    def test_req_p_020_detects_failed_or_missing_database_evidence(self):
        runner = load_runner()
        complete = {name: {"passed": True} for name in runner.SERVICES}
        self.assertTrue(runner.all_passed(complete))
        complete["d-space"]["passed"] = False
        self.assertFalse(runner.all_passed(complete))
        del complete["d-space"]
        self.assertFalse(runner.all_passed(complete))

    def test_req_p_023_snapshot_detects_content_not_only_row_count(self):
        runner = load_runner()
        before = {"room": {"rows": 3, "digest": "original"}}
        after = {"room": {"rows": 3, "digest": "overwritten"}}
        self.assertEqual(["room"], runner.changed_tables(before, after))
        self.assertEqual([], runner.changed_tables(before, before))

    def test_req_p_022_baseline_uses_fixed_git_blob(self):
        runner = load_runner()
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory)
            manifest = runner.materialize("d9d7abd", "d-space", target)
            self.assertIn("V4__space_write_support.sql", manifest)
            self.assertNotIn("V5__managed_space_projection.sql", manifest)
            self.assertEqual(64, len(manifest["R__seed_space.sql"]))
            self.assertIn("ON CONFLICT", (target / "R__seed_space.sql").read_text())

    def test_req_p_023_callback_sources_are_fixed_to_each_revision(self):
        runner = load_runner()
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory)
            candidate = runner.materialize_callbacks("3f8fe70", "d-space", target / "candidate")
            baseline = runner.materialize_callbacks("d9d7abd", "d-space", target / "baseline")
            self.assertEqual([], baseline)
            self.assertEqual(1, len(candidate))
            self.assertEqual("com.fudan.csp.dspace.infrastructure.SpaceSeedReplayGuard", candidate[0]["class"])
            self.assertEqual(64, len(candidate[0]["sha256"]))
            self.assertIn("R__seed_space.sql", Path(candidate[0]["source"]).read_text())

    def test_req_p_023_basecallback_is_discovered_from_identity_candidate(self):
        runner = load_runner()
        with tempfile.TemporaryDirectory() as directory:
            callbacks = runner.materialize_callbacks("cdea430", "d-identity", Path(directory))
            self.assertEqual(["com.fudan.csp.didentity.infrastructure.IdentitySeedGuardCallback"],
                             [callback["class"] for callback in callbacks])
            self.assertIn("extends BaseCallback", Path(callbacks[0]["source"]).read_text())


if __name__ == "__main__":
    unittest.main()
