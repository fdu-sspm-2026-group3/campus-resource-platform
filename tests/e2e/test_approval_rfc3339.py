"""RFC3339 client regression with real HTTP and exact instants."""
import datetime as dt
from fractions import Fraction
import unittest
import uuid
import workflow_http
from test_approval_script import configured, http_fixture


class Rfc3339WorkflowTests(unittest.TestCase):
    def audit(self, occurred, audit_time):
        record = {"id": 27, "actorId": 8, "actorType": "USER", "action": "SUBMITTED",
                  "fromStatus": None, "toStatus": "PENDING_L1", "details": {}, "occurredAt": occurred}
        event = {"eventId": "m2-room:record:27", "service": "m2-room", "resourceType": "ROOM_BOOKING",
                 "resourceId": "6", "actorId": 8, "actorType": "USER", "action": "ROOM_BOOKING_SUBMITTED",
                 "before": {"status": None}, "after": {"status": "PENDING_L1", "details": {}},
                 "occurredAt": audit_time, "requestId": str(uuid.uuid4())}
        with http_fixture(lambda _: (200, {"items": [event], "total": 1})) as (origin, requests):
            configured(origin).audit_projection(6, [record])
            self.assertEqual(1, len(requests))
            self.assertEqual("GET", requests[0]["method"])

    def test_req_x_011_actual_z_and_all_fraction_precisions(self):
        self.audit("2026-11-25T21:35:36.535529Z", "2026-11-25T21:35:36.535529+00:00")
        for digits in ("", "1", "12", "123", "1234", "12345", "123456", "1234567",
                       "12345678", "123456789", "123456789123456789"):
            with self.subTest(digits=digits):
                fraction = "." + digits if digits else ""
                self.audit("2026-11-25T21:35:36" + fraction + "Z",
                           "2026-11-26T05:35:36" + fraction + "+08:00")
                self.audit("2026-11-25T21:35:36" + fraction + "+00:00",
                           "2026-11-25T16:05:36" + fraction + "-05:30")

    def test_req_m2_009_submicrosecond_difference_is_rejected(self):
        for left, right in (("123456001", "123456002"), ("000000001", "000000002"),
                            ("123456789123456781", "123456789123456782")):
            with self.subTest(left=left):
                with self.assertRaisesRegex(AssertionError, "Audit occurrence time differs"):
                    self.audit("2026-11-25T21:35:36." + left + "+00:00",
                               "2026-11-25T21:35:36." + right + "+00:00")

    def test_req_m2_005_deadline_wait_keeps_fraction_and_positive_residual(self):
        now = dt.datetime(2026, 11, 25, 21, 35, 36, 123456, dt.timezone.utc)
        self.assertEqual(Fraction(1, 1000000000), workflow_http.remaining_seconds(
            "2026-11-25T21:35:36.123456001Z", now))
        self.assertEqual(Fraction(-1, 1000000000), workflow_http.remaining_seconds(
            "2026-11-26T05:35:36.123455999+08:00", now))


    def test_req_m2_009_empty_before_is_only_valid_for_no_prior_state(self):
        record = {"id": 42, "actorId": 8, "actorType": "USER", "action": "SUBMITTED",
                  "fromStatus": None, "toStatus": "PENDING_L1", "details": {},
                  "occurredAt": "2026-11-25T21:35:36.535529Z"}
        event = {"eventId": "m2-room:record:42", "service": "m2-room",
                 "resourceType": "ROOM_BOOKING", "resourceId": "9", "actorId": 8,
                 "actorType": "USER", "action": "ROOM_BOOKING_SUBMITTED", "before": {},
                 "after": {"status": "PENDING_L1", "details": {}},
                 "occurredAt": record["occurredAt"], "requestId": str(uuid.uuid4())}
        with http_fixture(lambda _: (200, {"items": [event], "total": 1})) as (origin, _):
            workflow = configured(origin)
            workflow.audit_projection(9, [record])
            record["fromStatus"] = "PENDING_L1"
            with self.assertRaisesRegex(AssertionError, "Audit transition differs"):
                workflow.audit_projection(9, [record])
            event["before"] = {"status": "APPROVED"}
            with self.assertRaisesRegex(AssertionError, "Audit transition differs"):
                workflow.audit_projection(9, [record])


if __name__ == "__main__":
    unittest.main()
