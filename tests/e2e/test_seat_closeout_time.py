"""Socket and precision regressions for the actual Python3.10 audit timestamp."""
import datetime as dt
from fractions import Fraction
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
import unittest
import uuid
import seat_closeout_support as support
from checkin_device_runner import Runner as DeviceRunner


class SeatTimeTests(unittest.TestCase):
    def audit(self):
        return {"eventId": "m1-seat:reservation:10:violated", "service": "m1-seat",
                "actorId": None, "actorType": "SYSTEM", "action": "SEAT_RESERVATION_VIOLATED",
                "resourceType": "SEAT_RESERVATION", "resourceId": "10",
                "before": {"status": "RESERVED"},
                "after": {"status": "VIOLATED", "source": "M1_SELF", "reason": "CHECKIN_TIMEOUT"},
                "occurredAt": "2026-11-26T03:02:25.310982432Z", "requestId": str(uuid.uuid4())}

    def test_req_d_004_actual_nine_fraction_audit_over_socket(self):
        event = self.audit()
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps({"items": [event], "total": 1}).encode())
            def log_message(self, *args):
                pass
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        worker = threading.Thread(target=server.serve_forever)
        worker.start()
        try:
            http = support.Http({"identity": f"http://127.0.0.1:{server.server_port}/api/d/identity/v1"})
            page = http.call("identity", "/audit-events")
            proof = support.audit_proof(page["items"], 10, "SEAT_RESERVATION", "SEAT_RESERVATION_VIOLATED")
            self.assertEqual(proof["occurredAt"], event["occurredAt"])
        finally:
            server.shutdown()
            server.server_close()
            worker.join()

    def delivered(self, schedule, sent, expected):
        row = {"messageId": "ntf_fixture", "status": "SENT", "sentAt": sent,
               "scheduledAt": schedule, "recipients": [{"userId": 14}],
               "subject": "test room4", "body": "test seat11"}
        inbox = [{key: row[key] for key in ("messageId", "status", "subject", "body")}]
        return support.delivery(row, inbox, 14, "room4", "seat11", expected)

    def test_req_x_008_schedule_offset_and_one_nanosecond_rejection(self):
        wanted = "2026-11-26T11:01:00.123456001+08:00"
        same = "2026-11-26T03:01:00.123456001Z"
        self.delivered(same, "2026-11-26T03:01:00.123456002Z", wanted)
        with self.assertRaisesRegex(support.Failure, "SCHEDULE_CHANGED"):
            self.delivered("2026-11-26T03:01:00.123456002Z", same, wanted)
        with self.assertRaisesRegex(support.Failure, "EARLY_DELIVERY"):
            self.delivered(same, "2026-11-26T03:01:00.123456000Z", wanted)

    def test_req_x_008_exact_instants_and_calendar_arithmetic(self):
        for digits in ("", "1", "12", "123", "1234", "12345", "123456", "1234567",
                       "12345678", "123456789", "123456789123456789"):
            fraction = "." + digits if digits else ""
            with self.subTest(digits=digits):
                self.assertEqual(support.exact("2026-11-26T03:01:00" + fraction + "Z"),
                                 support.exact("2026-11-25T21:31:00" + fraction + "-05:30"))
        self.assertEqual(support.exact("2026-11-26T03:01:00.123456002Z") -
                         support.exact("2026-11-26T03:01:00.123456001Z"), Fraction(1, 10**9))
        calendar = support.instant("2026-11-26T03:01:00.123456Z")
        self.assertEqual(calendar + dt.timedelta(minutes=1),
                         dt.datetime(2026, 11, 26, 3, 2, 0, 123456, dt.timezone.utc))
        self.assertEqual(support.instant("2026-11-26T03:01:00.123456000Z"), calendar)
        with self.assertRaisesRegex(support.Failure, "CALENDAR_PRECISION_REQUIRED"):
            support.instant("2026-11-26T03:01:00.123456001Z")

    def test_req_x_008_nanosecond_deadline_and_invalid_values(self):
        plan = {"before": "2026-11-26T03:01:00.123456001Z",
                "timeFrom": "2026-11-26T03:01:00.123456003Z"}
        with self.assertRaises(support.Pending):
            support.gate(plan, "before", "2026-11-26T03:01:00.123456000Z")
        support.gate(plan, "before", "2026-11-26T03:01:00.123456002Z")
        with self.assertRaisesRegex(support.Failure, "OBSERVATION_WINDOW_MISSED"):
            support.gate(plan, "before", "2026-11-26T03:01:00.123456003Z")
        for bad in ("2026-11-26T03:01:00", "2026-11-26T03:01:00+24:00",
                    "2026-02-30T03:01:00Z", "2026-11-26T25:01:00Z", "not-time"):
            with self.subTest(value=bad), self.assertRaises(support.Failure):
                support.exact(bad)

    def test_req_m1_005_legal_nanosecond_checkin_interval_is_exact(self):
        class DeviceFixture(DeviceRunner):
            def __init__(self, checked):
                self.checked = checked
                self.state = {"bookings": {"initial": {
                    "reservationId": 11, "timeFrom": "2026-11-26T03:00:00Z",
                    "timeTo": "2026-11-26T04:00:00Z",
                    "checkinDeadline": "2026-11-26T03:03:00Z"}}}
            def post(self, reservation, code, label, expected=(200,), role="student"):
                if expected != (200,):
                    return {"code": {404: "RESOURCE_NOT_FOUND", 401: "UNAUTHENTICATED",
                                    409: "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY"}[expected[0]]}
                return {"reservationId": reservation, "status": "CHECKED_IN",
                        "checkedInAt": self.checked, "alreadyApplied": label.startswith("repeat:")}
            def call(self, path, role="student", expected=(200,)):
                if expected == (404,):
                    return {"code": "RESOURCE_NOT_FOUND"}
                return {"status": "CHECKED_IN"}
        DeviceFixture("2026-11-26T03:00:00.000000001Z").check("initial", "private")
        DeviceFixture("2026-11-26T03:02:59.999999999Z").check("initial", "private")
        with self.assertRaisesRegex(support.Failure, "CHECKIN_TIMESTAMP_OUTSIDE_WINDOW"):
            DeviceFixture("2026-11-26T02:59:59.999999999Z").check("initial", "private")
        with self.assertRaisesRegex(support.Failure, "CHECKIN_TIMESTAMP_OUTSIDE_WINDOW"):
            DeviceFixture("2026-11-26T03:03:00.000000001Z").check("initial", "private")


if __name__ == "__main__":
    unittest.main()
