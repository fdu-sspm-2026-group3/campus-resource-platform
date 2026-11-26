"""REQ-X-013: regression boundaries using actual contracts, Git and schema evaluator."""
import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import yaml
import test_diff as fixtures
from test_diff import contract, CLI, ROOT

sys.path.insert(0, str(ROOT / "scripts/contracts"))
from document import load, operations
from validation import audit, validate


class BoundaryTest(unittest.TestCase):
    diff = fixtures.DiffTest.diff
    def test_req_x_013_property_names_matching_schema_annotations_are_not_ignored(self):
        old = contract()
        old["components"]["schemas"]["Item"]["properties"]["description"] = {"type": "string"}
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["properties"]["description"]["type"] = "integer"
        self.assertTrue(self.diff(old, new, 1)["breaking"])

    def test_req_x_013_nested_writeonly_removal_changes_response_contract(self):
        old = contract()
        old["components"]["schemas"]["Item"]["properties"]["hidden"] = {"type": "string", "writeOnly": True}
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["properties"]["hidden"]["writeOnly"] = False
        new["components"]["schemas"]["Item"]["required"].append("hidden")
        self.assertTrue(self.diff(old, new, 1)["breaking"])

    def test_req_x_013_all_real_contracts_expand_supported_operation_body_schemas(self):
        total = 0
        for filename in (ROOT / "contracts").glob("*.yaml"):
            for operation in operations(load(filename)).values():
                for branch in [operation.get("requestBody", {}), *operation.get("responses", {}).values()]:
                    for media in branch.get("content", {}).values():
                        self.assertEqual(audit(media.get("schema", True)), [], str(filename))
                        total += 1
        self.assertGreaterEqual(total, 500)

    def test_req_x_013_dynamic_additional_keys_never_leak_into_validation_diagnostics(self):
        marker = "private-field-value-marker"
        errors = validate({marker: 3}, {"type": "object", "additionalProperties": {"type": "string"}})
        self.assertTrue(errors)
        self.assertNotIn(marker, json.dumps(errors))

    def test_req_x_013_invalid_schema_structure_reports_unsupported(self):
        for schema in ({"type": "unknown"}, {"required": "id"}, {"type": "array", "items": []},
                       {"properties": {"id": True}, "required": ["id"]}):
            if schema.get("properties"):
                self.assertEqual(validate({}, schema)[0]["rule"], "REQUIRED")
            else:
                self.assertTrue(audit(schema))

    def test_req_x_013_git_mode_uses_branch_ancestor_and_sees_uncommitted_field_changes(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)
            (path / "contracts").mkdir()
            file = path / "contracts/fixture.yaml"
            file.write_text(yaml.safe_dump(contract()))
            def git(*args):
                return subprocess.check_output(["git", *args], cwd=path, text=True).strip()
            git("init", "-q")
            git("config", "user.name", "schema-fixture")
            git("config", "user.email", "fixture@example.invalid")
            git("add", ".")
            git("commit", "-qm", "base")
            base = git("rev-parse", "HEAD")
            new = contract()
            del new["components"]["schemas"]["Item"]["properties"]["note"]
            file.write_text(yaml.safe_dump(new))
            result = subprocess.run([sys.executable, "-B", str(CLI), "diff", "--base", base],
                                    cwd=path, capture_output=True, text=True)
            self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
            self.assertTrue(json.loads(result.stdout)["breaking"])


if __name__ == "__main__":
    unittest.main()
