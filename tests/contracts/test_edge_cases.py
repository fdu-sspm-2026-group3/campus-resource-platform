"""REQ-X-013: supported subset must not silently skip literal, annotation, or JSON number constraints."""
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
from runtime import decode
from validation import same
from validation import validate


class EdgeCaseTest(unittest.TestCase):
    diff = fixtures.DiffTest.diff

    def test_req_x_013_required_fields_declared_in_other_allof_branch_are_not_dropped(self):
        old = contract()
        old["components"]["schemas"]["Item"] = {
            "allOf": [{"type": "object", "properties": {"id": {"type": "integer"}},
                       "required": ["status"]},
                      {"properties": {"status": {"type": "string"}}}]}
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["allOf"][0]["required"] = []
        self.assertTrue(self.diff(old, new, 1)["breaking"])

    def test_req_x_013_unknown_schema_in_new_optional_field_is_unconfirmed(self):
        old = contract()
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["properties"]["extra"] = {
            "type": "array", "contains": {"type": "integer"}}
        self.assertTrue(self.diff(old, new, 2)["unsupported"])

    def test_req_x_013_const_object_literal_named_description_is_not_annotation(self):
        old = contract()
        old["components"]["schemas"]["Item"]["properties"]["note"] = {
            "const": {"description": "A"}}
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["properties"]["note"]["const"] = {"description": "B"}
        self.assertTrue(self.diff(old, new, 1)["breaking"])

    def test_req_x_013_top_schema_direction_annotations_changes_are_reported(self):
        old = contract()
        new = copy.deepcopy(old)
        new["components"]["schemas"]["Item"]["properties"]["note"]["writeOnly"] = True
        self.assertTrue(self.diff(old, new, 1)["breaking"])

    def test_req_x_013_json_numbers_are_finite_and_nested_equality_is_numeric(self):
        self.assertTrue(same({"value": [1]}, {"value": [1]}))
        self.assertFalse(same({"value": True}, {"value": 1}))
        with self.assertRaises(ValueError):
            decode('{"value":1e9999}')

    def test_req_x_013_large_json_integer_checked_exactly_without_float_overflow(self):
        value = 10 ** 400
        self.assertEqual(validate(value, {"type": "integer"}), [])
        self.assertEqual(validate(value, {"type": "integer", "format": "int64"})[0]["rule"], "FORMAT")

    def test_req_x_013_diff_response_header_removal_is_breaking(self):
        old = contract()
        response = old["paths"]["/items"]["post"]["responses"]["201"]
        response["headers"] = {"ETag": {"schema": {"type": "string"}}}
        new = copy.deepcopy(old)
        new["paths"]["/items"]["post"]["responses"]["201"]["headers"] = {}
        self.assertTrue(self.diff(old, new, 1)["breaking"])


if __name__ == "__main__":
    unittest.main()
