"""REQ-X-008 runner regression via a real HTTP fixture, not cloud business evidence."""
import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import tempfile
import threading
import unittest
from urllib.parse import parse_qs, urlsplit
import uuid

from seat_closeout_runner import Runner
import seat_closeout_support as support


class Fixture:
    def __init__(self):
        self.now = support.instant("2026-11-25T13:50:00+08:00")
        self.plan = support.plan_times(self.now, "2026-11-25T14:00:00+08:00")
        self.configs = {key: {"value": value, "version": 1} for key, value in (
            ("m1.remind.before-minutes", 15), ("m1.remind.grace-minutes", 10),
            ("m1.checkin.window-minutes", 15))}
        self.receipts, self.reservations, self.messages = {}, {}, {}
        self.calls, self.audit_enabled, self.service_allowed = [], True, True
        self.fail_live_creation = False
        self.events = {}
        fixture = self
        class Handler(BaseHTTPRequestHandler):
            def handle_call(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"null")
                status, result = fixture.respond(self.command, self.path, dict(self.headers), body)
                self.send_response(status)
                self.end_headers()
                self.wfile.write(json.dumps(result).encode())
            do_GET = do_POST = do_PUT = do_DELETE = handle_call
            def log_message(self, *args):
                pass
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever)
        self.thread.start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def message(self, reservation, kind, due):
        key = f"m1:reservation:{reservation['reservationId']}:" + (
            "violated" if kind == "VIOLATED" else "remind-" + kind.lower())
        if key not in self.messages:
            self.messages[key] = {"messageId": "msg-" + str(len(self.messages) + 1), "bizKey": key,
                "templateCode": "SEAT_VIOLATED" if kind == "VIOLATED" else "SEAT_REMIND_" + kind,
                "status": "SCHEDULED", "scheduledAt": due.isoformat(), "sentAt": None,
                "attemptCount": 0, "recipients": [{"userId": 12}], "subject": "R1 提醒", "body": "A2 提醒"}
        row = self.messages[key]
        if row["status"] == "SCHEDULED" and self.now >= due:
            row.update(status="SENT", sentAt=self.now.isoformat(), attemptCount=1)
        return row

    def advance(self):
        for row in self.reservations.values():
            start = support.instant(row["timeFrom"])
            if row["status"] == "RESERVED" and self.now >= start + dt.timedelta(
                    minutes=self.configs["m1.checkin.window-minutes"]["value"]):
                row["status"] = "VIOLATED"
                self.message(row, "VIOLATED", self.now)
            if row["status"] == "RESERVED":
                self.message(row, "BEFORE", start - dt.timedelta(minutes=row["before"]))
                if self.now >= start + dt.timedelta(minutes=row["grace"]):
                    self.message(row, "GRACE", start + dt.timedelta(minutes=row["grace"]))

    def respond(self, method, target, headers, body):
        self.advance()
        path, query = urlsplit(target).path, parse_qs(urlsplit(target).query)
        role = headers.get("Authorization", "").removeprefix("Bearer ")
        self.calls.append((method, path, headers, body))
        if path.endswith("/auth/login"):
            return 200, {"accessToken": body["username"]}
        if path.endswith("/me"):
            return 200, {"id": {"admin": 11, "student": 12, "other": 13, "service": 14}[role]}
        if path.endswith("/authorize"):
            return 200, {"allowed": self.service_allowed if role == "service" else
                         role == "admin" or body["permission"] == "SEAT_BOOK",
                         "matchedRoles": [], "reason": "CURRENT"}
        if "/configs/" in path:
            key = path.split("/configs/")[1]
            if method == "PUT":
                if role != "admin":
                    return 403, {}
                receipt = headers["Idempotency-Key"]
                if receipt not in self.receipts:
                    self.configs[key].update(value=body["value"], version=self.configs[key]["version"] + 1)
                    self.receipts[receipt] = dict(self.configs[key])
                return 200, self.receipts[receipt]
            return 200, self.configs[key]
        if path.endswith("/audit-events"):
            if role != "admin":
                return 403, {}
            reservation = self.reservations[int(query["resourceId"][0])]
            rid = reservation["reservationId"]
            if rid not in self.events:
                self.events[rid] = support_event(reservation, self.now)
            items = [self.events[rid]] if self.audit_enabled else []
            return 200, {"items": items, "total": len(items)}
        if path.endswith("/available-seats"):
            free = not any(row["status"] == "RESERVED" for row in self.reservations.values())
            return 200, [{"seatId": 21, "roomId": 7, "seatNo": "A2"}] if free else []
        if path.endswith("/rooms/7"):
            return 200, {"roomId": 7, "name": "R1"}
        if path.endswith("/checkin-code"):
            return 403, {}
        if path.endswith("/reservations") and method == "POST":
            if self.fail_live_creation and len(self.reservations) == 1 and headers["Idempotency-Key"] not in self.receipts:
                return 400, {}
            receipt = headers["Idempotency-Key"]
            if receipt not in self.receipts:
                rid = len(self.reservations) + 1
                row = {**body, "reservationId": rid, "roomId": 7, "roomName": "R1", "seatNo": "A2",
                       "status": "RESERVED", "checkinDeadline": (support.instant(body["timeFrom"]) +
                       dt.timedelta(minutes=self.configs["m1.checkin.window-minutes"]["value"])).isoformat(),
                       "before": self.configs["m1.remind.before-minutes"]["value"],
                       "grace": self.configs["m1.remind.grace-minutes"]["value"]}
                self.reservations[rid] = row
                self.receipts[receipt] = dict(row)
            return 201, self.receipts[receipt]
        if "/reservations/" in path:
            if role == "other":
                return 404, {}
            rid = int(path.rsplit("/", 1)[1].split(":")[0])
            row = self.reservations[rid]
            if path.endswith(":cancel"):
                row["status"] = "CANCELLED"
                for msg in self.messages.values():
                    if msg["bizKey"].startswith(f"m1:reservation:{rid}:"):
                        msg["status"] = "CANCELLED"
            return 200, row
        if path.endswith("/reservations"):
            return 403, {}
        if path.endswith("/violations"):
            if "userId" in query:
                return 403, {}
            rows = [{"reservationId": row["reservationId"], "userId": 12, "reason": "CHECKIN_TIMEOUT"}
                    for row in self.reservations.values() if row["status"] == "VIOLATED"]
            return 200, {"items": rows, "total": len(rows)}
        if path.endswith("/messages"):
            if "recipientUserId" in query:
                return 403, {}
            rows = [row for row in self.messages.values() if row["bizKey"] == query["bizKey"][0]]
            return 200, {"items": rows, "total": len(rows)}
        if "/messages/" in path:
            if role == "other" or method == "DELETE":
                return 403, {}
            return 200, next(row for row in self.messages.values() if row["messageId"] == path.rsplit("/", 1)[1])
        if "/inbox/" in path:
            return 404, {}
        if path.endswith("/inbox"):
            if role == "service":
                return 403, {}
            rows = [row for row in self.messages.values() if row["status"] == "SENT"] if role == "student" else []
            return 200, {"items": rows, "total": len(rows)}
        return 404, {}


def support_event(row, now):
    return {"eventId": f"m1-seat:reservation:{row['reservationId']}:violated", "requestId": str(uuid.uuid4()),
            "service": "m1-seat", "resourceType": "SEAT_RESERVATION", "resourceId": str(row["reservationId"]),
            "action": "SEAT_RESERVATION_VIOLATED", "actorType": "SYSTEM", "actorId": None,
            "before": {"status": "RESERVED"}, "after": {"status": "VIOLATED", "source": "M1_SELF", "reason": "CHECKIN_TIMEOUT"},
            "occurredAt": now.isoformat()}


class ReqX008RunnerTests(unittest.TestCase):
    def setUp(self):
        self.fixture = Fixture()
        self.folder = tempfile.TemporaryDirectory()
        token = str(Path(self.folder.name) / "service-token")
        support.write_json(token, {"environment": "test", "service": "m1-seat", "accessToken": "service"})
        self.settings = {"roomId": 7, "m1TokenFile": token, "testConfigExclusive": True,
                         "auditResourceType": "SEAT_RESERVATION", "auditAction": "SEAT_RESERVATION_VIOLATED",
                         **{role: {"username": role, "password": "fixture"} for role in ("admin", "student", "other")}}
        urls = {name: "http://127.0.0.1:" + str(self.fixture.server.server_port) + prefix
                for name, prefix in support.PREFIXES.items()}
        self.state = {"run": str(uuid.uuid4()), "plan": self.fixture.plan, "phase": "prepare",
                      "configs": {}, "operations": {}, "evidence": {}}
        self.saves = []
        self.runner = Runner(self.settings, self.state, lambda: self.saves.append(json.dumps(self.state)),
                             support.Http(urls), now=lambda: self.fixture.now, poll_seconds=.01)

    def tearDown(self):
        self.fixture.close()
        self.folder.cleanup()

    def through_grace(self):
        self.runner.prepare()
        self.assertEqual(self.state["phase"], "before")
        self.runner.prepare()
        self.assertEqual(len(self.fixture.reservations), 2)
        self.fixture.now = support.instant(self.fixture.plan["before"]) + dt.timedelta(seconds=1)
        self.runner.before()
        self.assertEqual(self.state["phase"], "grace")
        self.fixture.now = support.instant(self.fixture.plan["grace"]) + dt.timedelta(seconds=1)
        self.runner.grace()
        self.assertEqual(self.state["phase"], "expire")
        self.assertEqual(self.fixture.configs["m1.checkin.window-minutes"]["value"], 2)

    def test_req_x_008_http_full_phases_restore_and_precise_evidence(self):
        self.through_grace()
        self.fixture.now = support.instant(self.fixture.plan["newExpiry"]) + dt.timedelta(seconds=1)
        self.runner.expire()
        self.assertEqual(self.state["phase"], "complete")
        self.assertEqual(self.state["evidence"]["violated"]["status"], "SENT")
        self.runner.restore()
        self.assertEqual(self.fixture.configs["m1.remind.before-minutes"]["value"], 15)
        self.assertEqual(self.fixture.configs["m1.remind.grace-minutes"]["value"], 10)
        self.assertEqual(self.fixture.configs["m1.checkin.window-minutes"]["value"], 15)
        self.assertTrue(self.saves)
        self.assertNotIn("fixture", "".join(self.saves))
        self.assertFalse(any(method == "DELETE" and headers.get("Authorization") == "Bearer service"
                             for method, _, headers, _ in self.fixture.calls))
        self.assertFalse(any(method == "POST" and path.endswith("/audit-events")
                             for method, path, _, _ in self.fixture.calls))

    def test_req_d_004_missing_business_audit_stays_pending_never_complete(self):
        self.through_grace()
        self.fixture.audit_enabled = False
        self.fixture.now = support.instant(self.fixture.plan["newExpiry"]) + dt.timedelta(seconds=1)
        with self.assertRaises(support.Pending):
            self.runner.expire()
        self.assertEqual(self.state["phase"], "expire")
        self.assertNotIn("audit", self.state["evidence"])

    def test_req_x_008_current_service_authorization_denies_before_business_write(self):
        self.fixture.service_allowed = False
        with self.assertRaisesRegex(support.Failure, "CURRENT_PERMISSION_REQUIRED"):
            self.runner.prepare()
        self.assertFalse(self.fixture.reservations)

    def test_req_x_008_resume_after_cancel_and_config_change_reuses_original_schedule(self):
        self.fixture.fail_live_creation = True
        with self.assertRaisesRegex(support.Failure, "HTTP_m1_400"):
            self.runner.prepare()
        self.assertEqual(self.state["phase"], "prepare")
        self.assertEqual(self.fixture.reservations[1]["status"], "CANCELLED")
        self.assertEqual(self.fixture.configs["m1.remind.before-minutes"]["value"], 1)
        self.fixture.fail_live_creation = False
        self.runner.prepare()
        self.assertEqual(self.state["phase"], "before")
        self.assertEqual(len(self.fixture.reservations), 2)

    def test_req_x_008_audit_can_arrive_after_old_deadline_only_with_saved_early_violation_proof(self):
        self.through_grace()
        self.fixture.audit_enabled = False
        self.fixture.now = support.instant(self.fixture.plan["newExpiry"]) + dt.timedelta(seconds=1)
        with self.assertRaises(support.Pending):
            self.runner.expire()
        self.assertIn("violated", self.state["evidence"])
        self.fixture.audit_enabled = True
        self.fixture.now = support.instant(self.fixture.plan["oldExpiry"]) + dt.timedelta(minutes=2)
        self.runner.expire()
        self.assertEqual(self.state["phase"], "complete")

    def test_req_x_008_abort_restores_configs_but_does_not_announce_acceptance(self):
        self.runner.prepare()
        self.runner.restore()
        self.assertEqual(self.state["phase"], "aborted")
        self.assertTrue(self.state["restored"])
        self.assertEqual(self.fixture.reservations[2]["status"], "CANCELLED")
        self.assertNotIn("audit", self.state["evidence"])

    def test_req_x_008_restore_reconciles_unknown_creation_response_before_cleanup(self):
        self.runner.prepare()
        del self.state["liveReservation"]
        self.runner.restore()
        self.assertEqual(self.fixture.reservations[2]["status"], "CANCELLED")
        self.assertEqual(len(self.fixture.reservations), 2)
        self.assertEqual(self.state["phase"], "aborted")

    def test_req_d_004_audit_second_query_must_preserve_event_and_trace(self):
        self.through_grace()
        self.fixture.now = support.instant(self.fixture.plan["newExpiry"]) + dt.timedelta(seconds=1)
        self.fixture.advance()
        reservation = self.state["liveReservation"]["reservationId"]
        self.fixture.events[reservation] = support_event(self.fixture.reservations[reservation], self.fixture.now)
        original = self.fixture.respond
        count = [0]
        def corrupt_second_audit(method, target, headers, body):
            status, result = original(method, target, headers, body)
            if "/audit-events?" in target and headers.get("Authorization") == "Bearer admin":
                count[0] += 1
                if count[0] == 2:
                    result = {**result, "items": [{**result["items"][0], "requestId": str(uuid.uuid4())}]}
            return status, result
        self.fixture.respond = corrupt_second_audit
        with self.assertRaisesRegex(support.Failure, "AUDIT_EVENT_CHANGED"):
            self.runner.expire()
        self.assertEqual(self.state["phase"], "expire")
