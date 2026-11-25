"""REQ-X-013 / REQ-P-013: actual CLI and OpenAPI request/response contexts."""
import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]
CLI = ROOT / "scripts/contracts/check.py"


def contract():
    return {"openapi": "3.1.0", "info": {"title": "fixture", "version": "v1"},
            "components": {"schemas": {
                "Item": {"type": "object", "required": ["id", "status"], "properties": {
                    "id": {"type": "integer"}, "status": {"type": "string", "enum": ["A", "B"]},
                    "note": {"type": ["string", "null"]}}},
                "Error": {"type": "object", "required": ["code"], "properties": {"code": {"type": "string"}}}}},
            "paths": {"/items": {"post": {
                "requestBody": {"required": True, "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Item"}}}},
                "responses": {"201": {"description": "created", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Item"}}}},
                              "400": {"description": "error", "content": {"application/json": {"schema": {"$ref": "#/components/schemas/Error"}}}}}}}}}


class DiffTest(unittest.TestCase):
    def diff(self, old, new, expected):
        with tempfile.TemporaryDirectory() as folder:
            old_file, new_file = Path(folder) / "old.yaml", Path(folder) / "new.yaml"
            old_file.write_text(yaml.safe_dump(old))
            new_file.write_text(yaml.safe_dump(new))
            result = subprocess.run([sys.executable, "-B", str(CLI), "diff", "--old", str(old_file),
                                     "--new", str(new_file)], capture_output=True, text=True)
            self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
            return json.loads(result.stdout)

    def test_req_x_013_optional_addition_and_description_change_are_compatible(self):
        old = contract()
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["properties"]["extra"] = {"type": "string"}
        new["components"]["schemas"]["Item"]["description"] = "updated description"
        self.assertEqual(self.diff(old, new, 0)["breaking"], [])

    def test_req_x_013_shared_ref_reports_removed_field_in_both_directions(self):
        old = contract()
        new = copy.deepcopy(old)
        del new["components"]["schemas"]["Item"]["properties"]["note"]
        issues = self.diff(old, new, 1)["breaking"]
        self.assertEqual({item["direction"] for item in issues}, {"request", "response"})
        self.assertTrue(all("note" in item["location"] for item in issues))

    def test_req_x_013_type_enum_narrowing_and_required_flip_are_breaking(self):
        for change in ("type", "enum", "required"):
            with self.subTest(change=change):
                old = contract()
                new = copy.deepcopy(old)
                item = new["components"]["schemas"]["Item"]
                if change == "type":
                    item["properties"]["id"]["type"] = "string"
                elif change == "enum":
                    item["properties"]["status"]["enum"] = ["A"]
                else:
                    item["required"].remove("status")
                self.assertTrue(self.diff(old, new, 1)["breaking"])

    def test_req_x_013_enum_widening_is_request_compatible_response_breaking(self):
        old = contract()
        # Separate output schema so input widening cannot change the response.
        old["components"]["schemas"]["Output"] = copy.deepcopy(old["components"]["schemas"]["Item"])
        old["paths"]["/items"]["post"]["responses"]["201"]["content"]["application/json"]["schema"] = {"$ref": "#/components/schemas/Output"}
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["properties"]["status"]["enum"].append("C")
        self.assertEqual(self.diff(old, new, 0)["breaking"], [])
        new["components"]["schemas"]["Output"]["properties"]["status"]["enum"].append("C")
        issues = self.diff(old, new, 1)["breaking"]
        self.assertEqual({item["direction"] for item in issues}, {"response"})

    def test_req_x_013_allof_array_ref_and_error_response_field_are_checked(self):
        old = contract()
        old["components"]["schemas"]["Item"] = {"allOf": [
            {"type": "object", "required": ["items"], "properties": {
                "items": {"type": "array", "items": {"$ref": "#/components/schemas/Error"}}}},
            {"type": "object", "properties": {"total": {"type": "integer"}}}]}
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Error"]["properties"]["code"]["type"] = "integer"
        issues = self.diff(old, new, 1)["breaking"]
        self.assertTrue(any("items" in item["location"] for item in issues))
        self.assertTrue(any("400" in item["location"] for item in issues))

    def test_req_x_013_new_required_input_parameter_and_removed_status_are_breaking(self):
        old = contract()
        new = copy.deepcopy(old)
        new["paths"]["/items"]["post"]["parameters"] = [{"in": "query", "name": "filter", "required": True,
                                                       "schema": {"type": "string"}}]
        del new["paths"]["/items"]["post"]["responses"]["400"]
        issues = self.diff(old, new, 1)["breaking"]
        self.assertEqual({item["direction"] for item in issues}, {"request", "response"})

    def test_req_x_013_changed_unknown_constraint_is_indeterminate_not_pass(self):
        old = contract()
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["unevaluatedProperties"] = False
        result = self.diff(old, new, 2)
        self.assertTrue(result["unsupported"])


if __name__ == "__main__":
    unittest.main()
