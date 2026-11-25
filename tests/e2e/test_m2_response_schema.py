"""REQ-X-013 validates captured real M2 HTTP response bodies with owner's checker."""
import json
import os
from pathlib import Path
import sys
import unittest


class ResponseSchemaTests(unittest.TestCase):
    def test_req_x_013_actual_m2_http_responses_match_both_version_contracts(self):
        evidence_path = os.environ.get("M2_RESPONSE_SCHEMA_EVIDENCE")
        checker_path = os.environ.get("M2_SCHEMA_CHECKER_DIR")
        contract_root = os.environ.get("M2_SCHEMA_CONTRACT_DIR")
        self.assertTrue(evidence_path and checker_path and contract_root,
                        "All three schema verification inputs required")
        sys.path.insert(0, checker_path)
        from document import load, operations
        from runtime import response_schema
        from validation import audit, validate
        evidence = json.loads(Path(evidence_path).read_text())
        self.assertEqual("actual-spring-http-testcontainers-pg", evidence["source"])
        self.assertGreaterEqual(len(evidence["cases"]), 25)
        specs = {version: operations(load(next(Path(contract_root).glob(f"m2-room*{version}*yaml"))))
                 for version in ("v1", "v2")}
        success = errors = 0
        failures = []
        for case in evidence["cases"]:
            operation = specs[case["version"]].get((case["path"], case["method"].lower()))
            self.assertIsNotNone(operation, case["id"])
            schema, issue = response_schema(operation, case["status"], "application/json")
            self.assertEqual("", issue, case["id"])
            self.assertEqual([], audit(schema), case["id"])
            issues = validate(case["body"], schema)
            if issues:
                failures.append({"id": case["id"], "status": case["status"], "issues": issues})
            success += 200 <= case["status"] < 300
            errors += case["status"] >= 400
        self.assertEqual([], failures, json.dumps(failures, ensure_ascii=False))
        self.assertGreaterEqual(success, 18)
        self.assertGreaterEqual(errors, 5)
        print(f"M2_REAL_RESPONSE_SCHEMA_PASSED cases={len(evidence['cases'])} successBodies={success} errorBodies={errors}")


if __name__ == "__main__":
    unittest.main()
