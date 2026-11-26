"""Independent review must preserve failed runs and exact persisted timestamps."""
import copy
import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
import unittest
import uuid

import seat_closeout_recheck as review
from seat_closeout_support import Failure, Http, Pending


class RecheckTests(unittest.TestCase):
    def setUp(self):
        self.plan = {"timeFrom": "2026-11-26T03:00:00Z", "timeTo": "2026-11-26T04:00:00Z",
                     "newExpiry": "2026-11-26T03:02:00Z", "oldExpiry": "2026-11-26T03:03:00Z"}
        self.booking = {"reservationId": 11, "roomId": 4, "seatId": 11,
                        "timeFrom": self.plan["timeFrom"], "timeTo": self.plan["timeTo"],
                        "checkinDeadline": self.plan["oldExpiry"]}
        self.checkin = "2026-11-26T03:00:00.807449001Z"
        self.device = {"plan": self.plan, "bookings": {"initial": self.booking},
                       "evidence": {"checkin": {"checkedInAt": self.checkin, "reservationId": 11,
                                                "status": "CHECKED_IN"}}}
        self.current = {**self.booking, "status": "COMPLETED", "checkedInAt": self.checkin}
        self.event = {"eventId": "m1-seat:reservation:11:completed", "service": "m1-seat",
                      "actorType": "SYSTEM", "actorId": None, "action": "SEAT_RESERVATION_COMPLETED",
                      "resourceType": "SEAT_RESERVATION", "resourceId": "11",
                      "before": {"status": "CHECKED_IN"},
                      "after": {"status": "COMPLETED", "source": "M1_SELF"},
                      "occurredAt": "2026-11-26T04:00:00.000000001Z", "requestId": str(uuid.uuid4())}
        self.before = {"rooms": [{"roomId": 4, "completedReservations": 1,
                                  "activeSeatCount": 4, "turnoverRate": .25}]}
        self.stats = {"rooms": [{"roomId": 4, "completedReservations": 2,
                                 "activeSeatCount": 4, "turnoverRate": .5}]}
        self.now = "2026-11-26T04:00:00.000000002Z"

    def completion(self, current=None, events=None):
        return review.completion_proof(self.device, current or self.current,
            events if events is not None else [self.event], self.before, self.stats, self.now)

    def test_req_m1_007_completion_exact_socket_audit_and_no_state_changes(self):
        original = copy.deepcopy(self.device)
        event = self.event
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
            api = Http({"identity": f"http://127.0.0.1:{server.server_port}/api/d/identity/v1"})
            events = api.call("identity", "/audit-events")["items"]
            proof = self.completion(events=events)
            self.assertEqual(proof["completedDelta"], 1)
            self.assertEqual(proof["audit"]["occurredAt"], event["occurredAt"])
            self.assertEqual(self.device, original)
        finally:
            server.shutdown()
            server.server_close()
            worker.join()

    def test_req_m1_007_completion_one_ns_and_invalid_system_fields_rejected(self):
        bad = {**self.current, "checkedInAt": "2026-11-26T03:00:00.807449002Z"}
        with self.assertRaisesRegex(Failure, "CHECKED_IN_AT_CHANGED"):
            self.completion(current=bad)
        bad = {**self.event, "occurredAt": "2026-11-26T03:59:59.999999999Z"}
        with self.assertRaisesRegex(Failure, "COMPLETION_BEFORE_END"):
            self.completion(events=[bad])
        for change in ({"actorId": 1}, {"actorType": "USER"}, {"requestId": "bad"},
                       {"after": {**self.event["after"], "username": "private"}}):
            with self.subTest(change=change), self.assertRaises(Failure):
                self.completion(events=[{**self.event, **change}])
        with self.assertRaisesRegex(Failure, "AUDIT_NOT_UNIQUE"):
            self.completion(events=[self.event, self.event])

    def test_req_m1_007_completion_pending_is_not_pass_and_calendar_uses_requested_end(self):
        with self.assertRaises(Pending):
            review.completion_proof(self.device, self.current, [self.event], self.before,
                                    self.stats, "2026-11-26T03:59:59.999999999Z")
        with self.assertRaises(Pending):
            self.completion(current={**self.current, "status": "CHECKED_IN"})
        with self.assertRaises(Pending):
            self.completion(events=[])
        self.assertEqual(review.statistics_days(self.plan["timeTo"]),
                         ("2026-11-26", "2026-11-27"))
        with self.assertRaises(Failure):
            review.statistics_days("2026-11-26T04:00:00.000000001Z")
        bad_stats = copy.deepcopy(self.stats)
        bad_stats["rooms"][0]["turnoverRate"] = .25
        with self.assertRaisesRegex(Failure, "TURNOVER_INVALID"):
            review.completion_proof(self.device, self.current, [self.event],
                                    self.before, bad_stats, self.now)

    def test_req_m1_006_retrospective_expiry_keeps_failed_original_and_exact_window(self):
        state = {"phase": "aborted", "restored": True, "plan": self.plan,
                 "seatId": 10, "identities": {"student": 13},
                 "liveReservation": {**self.booking, "reservationId": 10, "seatId": 10},
                 "evidence": {"violated": {"messageId": "ntf_10", "status": "SENT",
                                           "sentAt": "2026-11-26T03:02:25.331388Z"}}}
        event = {**self.event, "eventId": "m1-seat:reservation:10:violated",
                 "action": "SEAT_RESERVATION_VIOLATED", "resourceId": "10",
                 "before": {"status": "RESERVED"},
                 "after": {"status": "VIOLATED", "source": "M1_SELF", "reason": "CHECKIN_TIMEOUT"},
                 "occurredAt": "2026-11-26T03:02:25.310982432Z"}
        violations = [{"reservationId": 10, "userId": 13, "reason": "CHECKIN_TIMEOUT",
                       "roomId": 4, "seatId": 10, "occurredAt": "2026-11-26T03:02:25.310982Z"}]
        current = {**state["liveReservation"], "status": "VIOLATED"}
        original = copy.deepcopy(state)
        proof = review.expiry_proof(state, current, violations, [{"seatId": 10}], [event])
        self.assertEqual(proof["originalPhase"], "aborted")
        self.assertEqual(proof["audit"]["occurredAt"], event["occurredAt"])
        self.assertEqual(state, original)
        bad = {**event, "occurredAt": "2026-11-26T03:03:00.000000001Z"}
        with self.assertRaisesRegex(Failure, "OUTSIDE_ORIGINAL_WINDOW"):
            review.expiry_proof(state, current, violations, [{"seatId": 10}], [bad])
        with self.assertRaisesRegex(Failure, "SEAT_NOT_RELEASED"):
            review.expiry_proof(state, current, violations, [], [event])


if __name__ == "__main__":
    unittest.main()
