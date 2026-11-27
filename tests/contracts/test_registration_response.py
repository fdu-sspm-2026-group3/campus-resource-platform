"""REQ-D-018: validate actual registration response shapes against the contract."""
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts/contracts"))
from document import load, operations
from validation import audit, validate


class RegistrationResponseTest(unittest.TestCase):
    def test_req_d_018_conflicts_include_both_registered_codes_and_uuid_trace(self):
        op = operations(load(ROOT / "contracts/d-identity.v1.yaml"))[("/auth/register", "post")]
        definition = op["responses"]["409"]["content"]["application/json"]["schema"]
        self.assertEqual([], audit(definition))
        for code in ("USERNAME_UNAVAILABLE", "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"):
            self.assertEqual([], validate({
                "code": code, "message": "注册资料冲突",
                "traceId": "00000000-0000-4000-8000-000000000001", "details": {},
            }, definition))
        self.assertTrue(validate({"code": "UNKNOWN", "message": "冲突"}, definition))


if __name__ == "__main__":
    unittest.main()
