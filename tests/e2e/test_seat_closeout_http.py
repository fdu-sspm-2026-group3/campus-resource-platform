"""REQ-X-008 tool tests: actual local HTTP transport, bounded time and strict evidence."""
import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import tempfile
import threading
import unittest
import uuid

import seat_closeout_http as flow
import seat_closeout_support as support


class ReqX008ToolTests(unittest.TestCase):
    def test_req_x_008_future_hour_plan_and_real_time_gates(self):
        now = dt.datetime.fromisoformat("2026-11-25T12:58:00+08:00")
        plan = support.plan_times(now)
        self.assertEqual(plan["timeFrom"], "2026-11-25T14:00:00+08:00")
        self.assertEqual(support.instant(plan["before"]), support.instant(plan["timeFrom"]) - dt.timedelta(minutes=1))
        self.assertEqual(support.instant(plan["newExpiry"]), support.instant(plan["timeFrom"]) + dt.timedelta(minutes=2))
        with self.assertRaisesRegex(support.Failure, "FUTURE_HOUR_REQUIRED"):
            support.plan_times(now, "2026-11-25T13:01:00+08:00")
        with self.assertRaisesRegex(support.Failure, "FUTURE_HOUR_REQUIRED"):
            support.plan_times(now, "2026-11-25T12:00:00+08:00")
        with self.assertRaises(support.Pending) as pending:
            support.gate(plan, "before", now)
        self.assertEqual(pending.exception.next_at, plan["before"])
        with self.assertRaisesRegex(support.Failure, "OBSERVATION_WINDOW_MISSED"):
            support.gate(plan, "grace", support.instant(plan["newExpiry"]))

    def test_req_x_008_poll_is_bounded_and_pending_is_not_pass(self):
        elapsed, waits = [0], []
        def sleep(seconds):
            elapsed[0] += seconds
            waits.append(seconds)
        with self.assertRaises(support.Pending):
            support.poll(lambda: None, seconds=3, monotonic=lambda: elapsed[0], sleep=sleep)
        self.assertEqual(elapsed[0], 3)
        self.assertTrue(waits)
        self.assertLessEqual(max(waits), 1)
        attempts = iter([None, {"status": "SENT"}])
        result = support.poll(lambda: next(attempts), seconds=3, monotonic=lambda: elapsed[0], sleep=sleep)
        self.assertEqual(result["status"], "SENT")

    def test_req_x_008_remote_acceptance_cannot_prove_delivery(self):
        row = self.message()
        inbox = [self.inbox(row)]
        proof = support.delivery(row, inbox, 91, "R1", "A2", scheduled="2026-11-25T13:59:00+08:00")
        self.assertEqual(proof["messageId"], row["messageId"])
        for mutation in ({"status": "SCHEDULED"}, {"sentAt": None},
                         {"recipients": [{"userId": 92}]}, {"body": "尚未渲染 ${seatNo}"}):
            broken = {**row, **mutation}
            with self.subTest(mutation=mutation), self.assertRaises(support.Failure):
                support.delivery(broken, inbox, 91, "R1", "A2")
        with self.assertRaisesRegex(support.Failure, "INBOX_DELIVERY_MISSING"):
            support.delivery(row, [], 91, "R1", "A2")
        with self.assertRaises(support.Failure):
            support.delivery(row, [{**inbox[0], "body": "another message"}], 91, "R1", "A2")
        with self.assertRaisesRegex(support.Failure, "SCHEDULE_CHANGED"):
            support.delivery(row, inbox, 91, "R1", "A2", scheduled="2026-11-25T13:58:00+08:00")

    def test_req_x_008_cancelled_schedule_stays_cancelled_without_inbox(self):
        row = {**self.message(), "status": "CANCELLED", "sentAt": None, "attemptCount": 0}
        support.cancelled(row, [], row["messageId"])
        for changed in ({**row, "status": "SENT"}, {**row, "attemptCount": 1}):
            with self.assertRaises(support.Failure):
                support.cancelled(changed, [], row["messageId"])
        with self.assertRaises(support.Failure):
            support.cancelled(row, [self.inbox(row)], row["messageId"])

    def test_req_d_004_missing_unrelated_or_duplicate_audit_cannot_pass(self):
        event = self.audit()
        proof = support.audit_proof([event], 12, "SEAT_RESERVATION", "SEAT_RESERVATION_VIOLATED")
        self.assertEqual(proof["eventId"], event["eventId"])
        for rows in ([], [{**event, "resourceType": "ROOM_BLOCK"}], [event, event],
                     [{**event, "resourceId": "13"}], [{**event, "after": {"status": "CANCELLED"}}],
                     [{**event, "requestId": "not-a-uuid"}],
                     [{**event, "after": {"status": "VIOLATED", "contactPhone": "personal"}}]):
            with self.subTest(rows=rows), self.assertRaises(support.Failure):
                support.audit_proof(rows, 12, "SEAT_RESERVATION", "SEAT_RESERVATION_VIOLATED")

    def test_req_d_004_frozen_system_source_reason_and_explicit_actor_are_required(self):
        event = self.audit()
        for mutation in (
            {"eventId": "m1:reservation:12:violated"},
            {"actorType": "USER", "actorId": 91},
            {"after": {"status": "VIOLATED", "source": "M3_MAINTENANCE", "reason": "CHECKIN_TIMEOUT"}},
            {"after": {"status": "VIOLATED", "source": "M1_SELF", "reason": "OTHER"}},
            {"source": "M1_SELF"},
        ):
            with self.subTest(mutation=mutation), self.assertRaises(support.Failure):
                support.audit_proof([{**event, **mutation}], 12, "SEAT_RESERVATION", "SEAT_RESERVATION_VIOLATED")
        missing_actor = {key: value for key, value in event.items() if key != "actorId"}
        with self.assertRaises(support.Failure):
            support.audit_proof([missing_actor], 12, "SEAT_RESERVATION", "SEAT_RESERVATION_VIOLATED")

    def test_req_d_005_config_change_and_restore_have_stable_receipts(self):
        journal = {"run": str(uuid.uuid4()), "configs": {}, "operations": {}}
        calls, saved = [], []
        current = {"key": "m1.remind.before-minutes", "value": 15, "version": 1}
        receipts = {}
        def api(service, path, **options):
            self.assertEqual(service, "identity")
            calls.append((path, options))
            if options.get("method") == "PUT":
                key = options["key"]
                if key not in receipts:
                    current.update(value=options["body"]["value"], version=current["version"] + 1)
                    receipts[key] = dict(current)
                return dict(receipts[key])
            return dict(current)
        store = lambda: saved.append(json.loads(json.dumps(journal)))
        support.change_config(api, journal, store, current["key"], 2, "setup-before")
        support.change_config(api, journal, store, current["key"], 2, "setup-before")
        self.assertEqual(current["version"], 2)
        self.assertEqual(journal["configs"][current["key"]]["original"]["value"], 15)
        self.assertTrue(saved)
        support.restore_configs(api, journal, store)
        self.assertEqual((current["value"], current["version"]), (15, 3))
        support.restore_configs(api, journal, store)
        self.assertEqual(current["version"], 3)
        writes = [opts for _, opts in calls if opts.get("method") == "PUT"]
        self.assertEqual(len({write["key"] for write in writes}), 2)
        self.assertTrue(all(write["trace"] for write in writes))

    def test_req_d_005_restore_refuses_external_version_even_same_value(self):
        journal = {"run": str(uuid.uuid4()), "operations": {}, "configs": {
            "m1.remind.before-minutes": {"original": {"value": 15, "version": 1},
                                       "last": {"value": 2, "version": 2}}}}
        calls = []
        def api(*args, **kwargs):
            calls.append(kwargs)
            return {"value": 2, "version": 3}
        with self.assertRaisesRegex(support.Failure, "CONFIG_CHANGED_EXTERNALLY"):
            support.restore_configs(api, journal, lambda: None)
        self.assertFalse(any(call.get("method") == "PUT" for call in calls))

    def test_req_d_005_unknown_config_response_can_replay_without_new_write(self):
        journal = {"run": str(uuid.uuid4()), "configs": {}, "operations": {}}
        current = {"value": 15, "version": 1}
        receipt = {}
        uncertain = [True]
        def api(*args, **kwargs):
            if kwargs.get("method") == "PUT":
                if not receipt:
                    current.update(value=2, version=2)
                    receipt.update(current)
                if uncertain.pop() if uncertain else False:
                    raise support.Failure("CONNECTION_FAILED")
                return dict(receipt)
            return dict(current)
        with self.assertRaisesRegex(support.Failure, "CONNECTION_FAILED"):
            support.change_config(api, journal, lambda: None, "m1.remind.before-minutes", 2, "before")
        support.change_config(api, journal, lambda: None, "m1.remind.before-minutes", 2, "before")
        self.assertEqual(current["version"], 2)

    def test_req_x_008_real_http_headers_errors_and_no_redirects(self):
        captured = []
        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                captured.append((self.path, dict(self.headers), json.loads(self.rfile.read(int(self.headers["Content-Length"])))))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b'{"allowed":true}')
            def do_GET(self):
                captured.append((self.path, dict(self.headers), None))
                self.send_response(302 if self.path.endswith("/redirect") else 403)
                self.send_header("Location", "http://127.0.0.1:1/secret")
                self.end_headers()
                self.wfile.write(b'{"message":"sensitive password"}')
            def log_message(self, *args):
                pass
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            base = "http://127.0.0.1:" + str(server.server_port)
            api = support.Http({"identity": base + "/api/d/identity/v1"})
            trace = str(uuid.uuid4())
            response = api.call("identity", "/authorize", method="POST", body={"subjectId": 9, "permission": "AUDIT_SUBMIT"},
                                token="test-service-token", caller="m1-seat", key="stable-key", trace=trace)
            self.assertTrue(response["allowed"])
            path, headers, body = captured[0]
            self.assertEqual(path, "/api/d/identity/v1/authorize")
            self.assertEqual(headers["Authorization"], "Bearer test-service-token")
            self.assertEqual(headers["X-Caller-Service"], "m1-seat")
            self.assertEqual(headers["Idempotency-Key"], "stable-key")
            self.assertEqual(headers["X-Request-Id"], trace)
            self.assertEqual(body["subjectId"], 9)
            for path, code in (("/forbidden", "HTTP_identity_403"), ("/redirect", "HTTP_identity_302")):
                with self.assertRaisesRegex(support.Failure, code) as error:
                    api.call("identity", path)
                self.assertNotIn("sensitive", str(error.exception))
            self.assertEqual(len(captured), 3)
        finally:
            server.shutdown()
            server.server_close()
            thread.join()
        for unsafe in ("http://cloud.example/api/d/identity/v1", "https://u:p@example.org/api/d/identity/v1",
                       "https://example.org/wrong-path"):
            with self.assertRaises(support.Failure):
                support.Http({"identity": unsafe})

    def test_req_x_008_private_state_rejects_repo_and_does_not_store_tokens(self):
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / "state"
            support.write_json(str(target), {"run": "example", "phase": "before"})
            self.assertEqual(target.stat().st_mode & 0o777, 0o600)
            self.assertEqual(support.read_json(str(target))["phase"], "before")
        with self.assertRaises(support.Failure):
            support.write_json(str(Path(__file__).parent / "unsafe-state"), {"run": "example"})
        self.assertTrue(callable(flow.main))

    @staticmethod
    def message():
        return {"messageId": "m-12", "bizKey": "m1:reservation:12:remind-before",
                "templateCode": "SEAT_REMIND_BEFORE", "status": "SENT",
                "sentAt": "2026-11-25T13:59:01+08:00", "attemptCount": 1,
                "scheduledAt": "2026-11-25T13:59:00+08:00",
                "recipients": [{"userId": 91}], "subject": "R1 提醒", "body": "A2 开始使用"}

    @staticmethod
    def inbox(row):
        return {key: row[key] for key in ("messageId", "status", "subject", "body")}

    @staticmethod
    def audit():
        return {"eventId": "m1-seat:reservation:12:violated", "requestId": str(uuid.uuid4()),
                "service": "m1-seat", "resourceType": "SEAT_RESERVATION", "resourceId": "12",
                "action": "SEAT_RESERVATION_VIOLATED", "actorType": "SYSTEM", "actorId": None,
                "before": {"status": "RESERVED"}, "after": {"status": "VIOLATED", "source": "M1_SELF", "reason": "CHECKIN_TIMEOUT"},
                "occurredAt": "2026-11-25T14:02:01+08:00"}


if __name__ == "__main__":
    unittest.main()
