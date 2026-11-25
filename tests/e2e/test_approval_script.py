"""REQ-X-011 script tests: real loopback HTTP; no service acceptance claim."""
from contextlib import contextmanager
import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
import urllib.parse
import urllib.request
import uuid

from workflow_http import Workflow


@contextmanager
def http_fixture(dispatch):
    requests = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            self.respond()

        def do_POST(self):
            self.respond()

        def do_PUT(self):
            self.respond()

        def respond(self):
            raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            request = {"method": self.command, "path": self.path,
                       "headers": dict(self.headers), "body": json.loads(raw) if raw else None}
            requests.append(request)
            status, body = dispatch(request)
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(body).encode())

        def log_message(self, *_):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    open_request = urllib.request.OpenerDirector.open

    def fixture_only(opener, request, *args, **kwargs):
        if urllib.parse.urlsplit(request.full_url).port != server.server_port:
            raise AssertionError("Script ignored configured E2E endpoint")
        return open_request(opener, request, *args, **kwargs)

    try:
        with patch("urllib.request.OpenerDirector.open", new=fixture_only):
            yield f"http://127.0.0.1:{server.server_port}", requests
    finally:
        server.shutdown()
        server.server_close()
        thread.join()


def configured(origin):
    workflow = Workflow.__new__(Workflow)
    workflow.settings = {"baseUrls": {service: origin + "/api/" + service + ("/v2" if service == "m2" else "/v1")
                                     for service in ("identity", "m1", "m2", "notify", "space", "m3")},
                         "waitSeconds": 1, "pollSeconds": .01}
    workflow.settings["baseUrls"]["space"] = origin + "/api/d/space/v2/consumer"
    workflow.actors = {role: role + "-fixture" for role in ("admin", "student", "maintainer", "m2", "m3")}
    workflow.ids = {"admin": 10, "student": 11, "maintainer": 12}
    workflow.room = 7
    return workflow


class ApprovalScriptTests(unittest.TestCase):
    def test_req_x_011_space_consumer_default_and_explicit_exact_endpoint(self):
        consumer = "/api/d/space/v2/consumer"
        room = {"roomId": 7, "roomType": "LAB", "type": "LAB", "active": True}
        with http_fixture(lambda _: (200, room)) as (origin, requests):
            workflow = configured(origin)
            workflow.settings["baseUrls"]["space"] = origin + consumer
            workflow.room_data = workflow.call("space", "/rooms/7", role="student")
            self.assertEqual("LAB", workflow.actual_room_type())
            self.assertEqual(consumer + "/rooms/7", requests[0]["path"])
            workflow.settings["baseUrls"].pop("space")
            self.assertEqual("http://localhost:28085" + consumer, workflow.endpoint("space"))

    def test_req_x_011_only_space_accepts_exact_consumer_prefix(self):
        workflow = configured("http://127.0.0.1:1")
        for wrong in ("/api/d/space/v1", "/api/d/space/v2", "/api/d/space/v2/consumer-extra",
                      "/api/other/v2/consumer", "/api/d/space/v2/consumer/"):
            workflow.settings["baseUrls"]["space"] = "http://127.0.0.1:1" + wrong
            with self.assertRaisesRegex(AssertionError, "^Unsafe E2E endpoint$"):
                workflow.endpoint("space")
        workflow.settings["baseUrls"]["notify"] = "http://127.0.0.1:1/api/d/space/v2/consumer"
        with self.assertRaisesRegex(AssertionError, "^Unsafe E2E endpoint$"):
            workflow.endpoint("notify")

    def test_req_x_011_block_queries_page_past_old_history(self):
        def dispatch(request):
            page = int(urllib.parse.parse_qs(urllib.parse.urlsplit(request["path"]).query).get("page", [0])[0])
            items = [{"source": "M2_APPROVAL", "sourceRef": str(i), "status": "RELEASED"}
                     for i in range(page * 100, min(101, (page + 1) * 100))]
            return 200, {"items": items, "total": 101}

        with http_fixture(dispatch) as (origin, requests):
            block = configured(origin).block("M2_APPROVAL", 100)
            self.assertEqual("100", block["sourceRef"])
            self.assertEqual(2, len(requests))

    def test_req_x_011_new_m2_consumers_require_v2_endpoint(self):
        with http_fixture(lambda _: (200, {"ok": True})) as (origin, requests):
            workflow = configured(origin)
            workflow.settings["baseUrls"]["m2"] = origin + "/api/m2/v2"
            self.assertEqual({"ok": True}, workflow.call("m2", "/approval-rules", role="admin"))
            self.assertEqual("/api/m2/v2/approval-rules", requests[0]["path"])
            workflow.settings["baseUrls"]["m2"] = origin + "/api/m2/v1"
            with self.assertRaisesRegex(AssertionError, "^M2 E2E requires v2 endpoint$"):
                workflow.call("m2", "/approval-rules", role="admin")

    def test_req_x_011_negative_submission_precheck_is_not_a_durable_receipt(self):
        def dispatch(_):
            return 409, {"code": "APPROVAL_RULE_AMBIGUOUS", "message": "fixture ambiguity",
                         "traceId": str(uuid.uuid4()), "details": {}}

        with http_fixture(dispatch) as (origin, _):
            result = configured(origin).submit(("2026-12-01T09:00:00+08:00", "2026-12-01T10:00:00+08:00"),
                                               "精确用途", expected=(409,))
            self.assertEqual("APPROVAL_RULE_AMBIGUOUS", result["code"])

    def test_req_m2_009_optional_null_addresses_preserve_actual_recipient_identity(self):
        message = {"messageId": "ntf_recipient", "bizKey": "event", "templateCode": "M2_WORKFLOW_EVENT",
                   "status": "SENT", "channel": "LOG", "body": "真实测试",
                   "recipients": [{"userId": 11, "email": None, "wechatOpenId": None}]}

        def dispatch(request):
            if request["method"] == "PUT":
                return 200, {"messageId": "ntf_recipient", "readAt": "2026-11-25T02:00:00Z"}
            own = "/messages?" in request["path"] or request["headers"]["Authorization"] == "Bearer student-fixture"
            return 200, {"items": [message] if own else [], "total": int(own)}

        with http_fixture(dispatch) as (origin, _):
            configured(origin).notification_projection("event", "student")

    def test_req_x_011_projection_pages_include_later_inbox_records(self):
        def dispatch(request):
            page = int(urllib.parse.parse_qs(urllib.parse.urlsplit(request["path"]).query)["page"][0])
            return 200, {"items": [{"messageId": str(i)} for i in range(page * 100, min(101, (page + 1) * 100))],
                         "total": 101, "page": page, "size": 100}

        with http_fixture(dispatch) as (origin, requests):
            rows = configured(origin).pages("notify", "/inbox?unreadOnly=false", role="student")
            self.assertEqual(101, len(rows))
            self.assertEqual("100", rows[-1]["messageId"])
            self.assertEqual(2, len(requests))

    def test_req_m2_009_notify_string_id_visible_only_in_actual_recipient_inbox(self):
        message = {"messageId": "ntf_actual_string", "bizKey": "m2-room:record:101:user:11",
                   "templateCode": "M2_WORKFLOW_EVENT", "status": "SENT", "channel": "LOG",
                   "recipients": [{"userId": 11}], "body": "真实测试消息"}

        def dispatch(request):
            if "/messages?" in request["path"]:
                return 200, {"items": [message], "total": 1}
            if "/inbox?" in request["path"]:
                own = request["headers"]["Authorization"] == "Bearer student-fixture"
                return 200, {"items": [message] if own else [], "total": 1 if own else 0}
            return 200, {"messageId": message["messageId"], "readAt": "2026-11-25T02:00:00Z"}

        with http_fixture(dispatch) as (origin, requests):
            workflow = configured(origin)
            workflow.notification_projection("m2-room:record:101:user:11", "student")
            read = [r for r in requests if r["method"] == "PUT"]
            self.assertEqual(2, len(read))
            self.assertEqual(read[0]["headers"]["Idempotency-Key"], read[1]["headers"]["Idempotency-Key"])
            self.assertTrue(all(r["body"] is None for r in read))

    def test_req_m2_009_wrong_recipient_cannot_pass_notification_projection(self):
        message = {"messageId": "ntf_wrong", "bizKey": "event", "templateCode": "M2_WORKFLOW_EVENT",
                   "status": "SENT", "recipients": [{"userId": 99}]}
        with http_fixture(lambda _: (200, {"items": [message], "total": 1})) as (origin, _):
            with self.assertRaisesRegex(AssertionError, "Notification recipient differs"):
                configured(origin).notification_projection("event", "student")

    def test_req_m2_009_audit_maps_each_real_record_and_rejects_invalid_uuid(self):
        record = {"id": 101, "actorId": 11, "actorType": "USER", "action": "CANCEL_REQUESTED",
                  "fromStatus": "APPROVED", "toStatus": "CANCEL_PENDING_L1",
                  "occurredAt": "2026-11-25T02:00:00Z", "details": {}}
        event = {"eventId": "m2-room:record:101", "service": "m2-room", "resourceType": "ROOM_BOOKING",
                 "resourceId": "501", "actorId": 11, "actorType": "USER", "action": "ROOM_BOOKING_CANCEL_REQUESTED",
                 "before": {"status": "APPROVED"}, "after": {"status": "CANCEL_PENDING_L1", "details": {}},
                 "occurredAt": record["occurredAt"], "requestId": str(uuid.uuid4())}
        with http_fixture(lambda _: (200, {"items": [event], "total": 1})) as (origin, requests):
            workflow = configured(origin)
            workflow.audit_projection(501, [record])
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(requests[0]["path"]).query)
            self.assertEqual(["501"], query["resourceId"])
            self.assertEqual(["m2-room"], query["service"])
            event["requestId"] = "non-uuid"
            with self.assertRaisesRegex(AssertionError, "Audit requestId is not UUID"):
                workflow.audit_projection(501, [record])

    def test_req_m2_005_deadline_wait_uses_http_and_retains_occupancy_on_cancel_expiry(self):
        with http_fixture(lambda _: (200, {"status": "APPROVED", "cancellationChain": [{"status": "EXPIRED"}]})) as (origin, requests):
            result = configured(origin).wait_expiry(101, "APPROVED", "cancellationChain", 0)
            self.assertEqual("EXPIRED", result["cancellationChain"][0]["status"])
            self.assertEqual(["GET"], [r["method"] for r in requests])

    def test_req_m2_003_rule_payload_uses_actual_type_priority_and_two_subjects(self):
        with http_fixture(lambda r: (200, {"version": 12, **r["body"]})) as (origin, requests):
            workflow = configured(origin)
            workflow.ids.update(approver1=20, approver2=21)
            workflow.room_data = {"type": "LAB"}
            workflow.put_rules([workflow.rule("精确用途", 10, (20, 21), (3, 4), room_type="LAB")])
            rule = requests[0]["body"]["rules"][0]
            self.assertEqual({"roomType": "LAB", "purpose": "精确用途", "priority": 10,
                              "minMinutes": 60, "maxMinutes": 60, "nodes": [
                                  {"approverId": 20, "timeoutMinutes": 3},
                                  {"approverId": 21, "timeoutMinutes": 4}]}, rule)

    def test_req_m2_003_missing_type_fails_without_fabricating_exact_type(self):
        workflow = configured("http://127.0.0.1:1")
        workflow.room_data = {"roomId": 7}
        with self.assertRaisesRegex(AssertionError, "Actual D-space room.type required"):
            workflow.actual_room_type()

    def test_req_m2_003_two_levels_do_not_claim_before_final_and_replay_receipt(self):
        def dispatch(request):
            if "/room-blocks?" in request["path"]:
                return 200, {"items": [], "total": 0}
            if request["method"] == "GET":
                return 200, {"status": "APPROVED", "syncStatus": "SYNCED"}
            role = request["headers"]["Authorization"]
            result = ({"status": "PENDING_L2", "currentLevel": 2} if role.endswith("approver1-fixture")
                      else {"status": "APPROVAL_PENDING_SYNC", "syncStatus": "PENDING"})
            return (200 if role.endswith("approver1-fixture") else 202), result

        with http_fixture(dispatch) as (origin, requests):
            workflow = configured(origin)
            workflow.actors.update(approver1="approver1-fixture", approver2="approver2-fixture")
            workflow.approve_chain(101, ("approver1", "approver2"))
            actions = [r for r in requests if r["method"] == "POST"]
            self.assertEqual(3, len(actions))
            self.assertEqual(actions[-1]["headers"]["Idempotency-Key"], actions[-2]["headers"]["Idempotency-Key"])
            self.assertEqual(actions[-1]["body"], actions[-2]["body"])

    def test_req_x_011_claim_conflict_receipt_stays_stable_after_real_reservation_cancel(self):
        conflict = {"code": "ROOM_TIME_CONFLICT", "message": "fixture conflict",
                    "traceId": str(uuid.uuid4()), "details": {"roomId": 7, "sourceRef": "101"}}

        def dispatch(request):
            if "/available-seats?" in request["path"]:
                return 200, [{"seatId": 31}]
            if request["path"].endswith("/reservations"):
                return 201, {"reservationId": 401}
            if request["path"].endswith(":claim"):
                return 409, conflict
            if request["path"].endswith(":cancel"):
                return 200, {"status": "CANCELLED"}
            if "/availability-check?" in request["path"]:
                return 200, {"bookable": True}
            if "/room-blocks?" in request["path"]:
                return 200, {"items": [], "total": 0}
            return 200, {}

        with http_fixture(dispatch) as (origin, requests):
            workflow = configured(origin)
            workflow.ids["approver2"] = 21
            body = {"bookingId": 101, "roomId": 7, "timeFrom": "2026-12-01T09:00:00+08:00",
                    "timeTo": "2026-12-01T10:00:00+08:00"}
            workflow.durable_claim_conflict(body)
            claims = [r for r in requests if r["path"].endswith(":claim")]
            self.assertEqual(3, len(claims))
            self.assertEqual(["M2_APPROVAL:101:block"] * 3, [r["headers"]["Idempotency-Key"] for r in claims])
            self.assertEqual([claims[0]["body"]] * 3, [r["body"] for r in claims])
            self.assertEqual(21, claims[0]["body"]["requestedBy"])
            self.assertEqual("教室申请审批通过", claims[0]["body"]["reason"])
            cancel = next(i for i, r in enumerate(requests) if r["path"].endswith(":cancel"))
            self.assertLess(requests.index(claims[1]), cancel)
            self.assertGreater(requests.index(claims[2]), cancel)

    def test_req_x_011_configured_endpoint_and_write_identity(self):
        with http_fixture(lambda _: (200, {"ok": True})) as (origin, requests):
            workflow = configured(origin)
            self.assertEqual({"ok": True}, workflow.call(
                "m1", "/room-blocks:claim", role="m2", method="POST", body={"sourceRef": "101"}, key="claim-101"))
            request = requests[0]
            self.assertEqual("/api/m1/v1/room-blocks:claim", request["path"])
            self.assertEqual("Bearer m2-fixture", request["headers"]["Authorization"])
            self.assertEqual("m2-room", request["headers"]["X-Caller-Service"])
            self.assertEqual("claim-101", request["headers"]["Idempotency-Key"])
            self.assertEqual(str(uuid.UUID(request["headers"]["X-Request-Id"])), request["headers"]["X-Request-Id"])

    def test_req_x_011_endpoint_rejects_embedded_credentials(self):
        workflow = configured("https://secret-user:secret-password@example.invalid")
        with patch("urllib.request.urlopen", side_effect=AssertionError("Unsafe endpoint reached HTTP")):
            with self.assertRaisesRegex(AssertionError, "^Unsafe E2E endpoint$"):
                workflow.call("identity", "/me", role="student")

    def test_req_m2_003_real_approvers_self_authorization(self):
        def dispatch(request):
            role = request["headers"].get("Authorization", "").replace("Bearer ", "").replace("-token", "")
            if request["path"].endswith("/auth/login"):
                return 200, {"accessToken": request["body"]["username"] + "-token"}
            if request["path"].endswith("/me"):
                return 200, {"id": {"approver1": 20, "approver2": 21}[role]}
            body = request["body"]
            return 200, {"allowed": body["permission"] == "ROOM_BOOKING_APPROVE",
                         "reason": "TEST_FIXTURE", "matchedRoles": []}

        with http_fixture(dispatch) as (origin, requests):
            workflow = configured(origin)
            workflow.settings.update({role: {"username": role, "password": "fixture-password"}
                                      for role in ("approver1", "approver2")})
            workflow.load_approvers()
            self.assertEqual(20, workflow.ids["approver1"])
            self.assertEqual(21, workflow.ids["approver2"])
            auth = [r for r in requests if r["path"].endswith("/authorize")]
            self.assertEqual([20, 20, 21, 21], [r["body"]["subjectId"] for r in auth])
            self.assertEqual([{"roomId": 7}] * 4, [r["body"]["resource"] for r in auth])
            self.assertEqual(["Bearer approver1-token"] * 2 + ["Bearer approver2-token"] * 2,
                             [r["headers"]["Authorization"] for r in auth])

    def test_req_m2_003_approver_online_denial_fails_preflight(self):
        def dispatch(request):
            if request["path"].endswith("/auth/login"):
                return 200, {"accessToken": "approver-token"}
            if request["path"].endswith("/me"):
                return 200, {"id": 20}
            return 200, {"allowed": False, "reason": "ROLE_MISSING", "matchedRoles": []}

        with http_fixture(dispatch) as (origin, _):
            workflow = configured(origin)
            workflow.settings["approver1"] = {"username": "fixture", "password": "fixture"}
            with self.assertRaisesRegex(AssertionError, "Current ROOM_BOOKING_APPROVE required"):
                workflow.load_approvers()

    def test_req_m2_007_approved_cancel_runs_chain_before_release(self):
        def dispatch(request):
            if request["path"].endswith(":cancel"):
                return 200, {"status": "CANCEL_PENDING_L1", "currentLevel": 1}
            if request["path"].endswith(":approve"):
                return 200, {"status": "CANCELLED", "syncStatus": "SYNCED"}
            if "/room-blocks?" in request["path"]:
                return 200, {"total": 1, "items": [{"source": "M2_APPROVAL", "sourceRef": "101",
                                       "status": "RELEASED" if any(
                                           r["path"].endswith(":approve") for r in requests) else "ACTIVE"}]}
            return 200, {"status": "CANCELLED", "syncStatus": "SYNCED"}

        with http_fixture(dispatch) as (origin, requests):
            workflow = configured(origin)
            workflow.cancel_approved(101, ("admin",))
            actions = [r for r in requests if r["method"] == "POST"]
            self.assertEqual([":cancel", ":approve"], [r["path"][r["path"].index(":"):] for r in actions])
            self.assertTrue(all(r["headers"]["Idempotency-Key"] for r in actions))


if __name__ == "__main__":
    unittest.main()
