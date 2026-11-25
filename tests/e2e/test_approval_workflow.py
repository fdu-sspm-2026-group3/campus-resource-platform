"""REQ-X-011 complete script orchestration against stateful HTTP infrastructure.

This fixture checks the client, not the real Java services or business acceptance.
"""
from copy import deepcopy
import datetime as dt
import io
import re
import unittest
from contextlib import redirect_stdout
from urllib.parse import parse_qs, urlsplit

from test_approval_script import configured, http_fixture


class WorkflowHttpState:
    def __init__(self):
        self.rules, self.bookings, self.blocks, self.records = [], {}, [], {}
        self.receipts, self.reservations, self.messages = {}, {}, {}
        self.ids = {"admin": 10, "student": 11, "maintainer": 12, "approver1": 20, "approver2": 21}
        self.version = 0
        self.ticket = 701

    def record(self, booking, action, actor, before):
        rows = self.records[booking["bookingId"]]
        rows.append({"id": booking["bookingId"] * 100 + len(rows), "action": action,
                     "actorType": "SYSTEM" if actor is None else "USER", "actorId": actor,
                     "fromStatus": before, "toStatus": booking["status"], "details": {},
                     "occurredAt": dt.datetime.now(dt.timezone.utc).isoformat()})
        recipients = {11}
        if booking.get("currentLevel"):
            chain = "cancellationChain" if booking["status"].startswith("CANCEL_") else "approvalChain"
            recipients.add(booking[chain][booking["currentLevel"] - 1]["approverId"])
        for subject in recipients:
            key = f"m2-room:record:{rows[-1]['id']}:user:{subject}"
            self.messages[key] = {"messageId": f"ntf_{rows[-1]['id']}_{subject}", "bizKey": key,
                                  "templateCode": "M2_WORKFLOW_EVENT", "recipients": [{"userId": subject, "email": None}],
                                  "status": "SENT", "body": "HTTP script fixture", "channel": "LOG"}

    def dispatch(self, request):
        path, query = urlsplit(request["path"]).path, parse_qs(urlsplit(request["path"]).query)
        role = request["headers"].get("Authorization", "").replace("Bearer ", "").replace("-fixture", "").replace("-token", "")
        method, body = request["method"], request["body"]
        key = (role, path, request["headers"].get("Idempotency-Key"))
        if method != "GET" and key in self.receipts:
            return deepcopy(self.receipts[key])
        status, result = self.apply(path, query, method, body, role, request)
        if method != "GET" and (status < 300 or result.get("code") == "ROOM_TIME_CONFLICT"):
            self.receipts[key] = deepcopy((status, result))
        return status, deepcopy(result)

    def page(self, items):
        return 200, {"items": items, "total": len(items)}

    def apply(self, path, query, method, body, role, request):
        if path.endswith("/auth/login"):
            return 200, {"accessToken": body["username"] + "-token"}
        if path.endswith("/me"):
            return 200, {"id": self.ids[role]}
        if path.endswith("/authorize"):
            return 200, {"allowed": body["permission"] == "ROOM_BOOKING_APPROVE", "matchedRoles": [], "reason": "FIXTURE"}
        if path == "/api/d/space/v2/consumer/rooms/7":
            return 200, {"roomId": 7, "roomType": "LAB", "type": "LAB", "active": True}
        if path == "/api/d/space/v2/consumer/rooms/7/open-windows":
            return 200, {"roomId": 7, "date": query["date"][0], "available": True,
                         "exceptionReason": None, "windows": [{"from": "09:00", "to": "12:00"}]}
        if "/availability-check?" in request["path"]:
            return 200, {"bookable": not self.active(query)}
        if "/available-seats?" in request["path"]:
            return 200, [] if self.active(query) else [{"seatId": 31}]
        if path.endswith("/room-blocks"):
            return self.page(self.blocks)
        if path.endswith("/reservations"):
            self.reservations[401] = body
            return 201, {"reservationId": 401}
        if path.endswith("/reservations/401:cancel"):
            self.reservations.clear()
            return 200, {"status": "CANCELLED"}
        if path.endswith("/room-blocks:claim"):
            key = request["headers"]["Idempotency-Key"]
            if key not in self.receipts:
                self.receipts[key] = (409, {"code": "ROOM_TIME_CONFLICT", "message": "fixture",
                                             "traceId": request["headers"]["X-Request-Id"],
                                             "details": {"roomId": 7, "sourceRef": body["sourceRef"]}})
            return self.receipts[key]
        if path.endswith("/approval-rules"):
            if method == "PUT":
                self.rules = body["rules"]
                self.version += 1
            return 200, {"version": self.version, "rules": self.rules}
        if path.endswith("/room-bookings") and method == "POST":
            duration = int((dt.datetime.fromisoformat(body["timeTo"]) - dt.datetime.fromisoformat(body["timeFrom"])).total_seconds() / 60)
            matches = [r for r in self.rules if r["roomType"] in ("ANY", "LAB") and r["purpose"] in ("ANY", body["purpose"])
                       and r["minMinutes"] <= duration <= r["maxMinutes"]]
            matches.sort(key=lambda rule: rule["priority"], reverse=True)
            if not matches or len(matches) > 1 and matches[0]["priority"] == matches[1]["priority"]:
                return 409, {"code": "APPROVAL_RULE_AMBIGUOUS" if matches else "APPROVAL_CHAIN_NOT_CONFIGURED"}
            booking = {k: v for k, v in body.items() if k != "contactPhone"}
            booking.update(bookingId=len(self.bookings) + 101, applicantId=11, status="PENDING_L1",
                           currentLevel=1, ruleVersion=self.version, syncStatus="NOT_REQUIRED")
            booking["approvalChain"] = self.nodes(matches[0]["nodes"])
            booking["cancellationChain"] = []
            self.bookings[booking["bookingId"]] = booking
            self.records[booking["bookingId"]] = []
            self.record(booking, "SUBMITTED", 11, None)
            return 201, booking
        match = re.search(r"/room-bookings/(\d+)(.*)$", path)
        if match:
            booking = self.bookings[int(match[1])]
            suffix = match[2]
            if suffix == "/timeline":
                return 200, {"records": self.records[booking["bookingId"]]}
            if method == "GET":
                return 200, booking
            before = booking["status"]
            cancellation = before.startswith("CANCEL_PENDING_")
            chain = booking["cancellationChain"] if cancellation else booking["approvalChain"]
            level = booking.get("currentLevel") or 1
            if suffix == ":cancel":
                if cancellation:
                    return 409, {"code": "BOOKING_ALREADY_FINALIZED"}
                if before == "APPROVED":
                    booking.update(status="CANCEL_PENDING_L1", currentLevel=1)
                    booking["cancellationChain"] = self.nodes(booking["approvalChain"])
                    self.record(booking, "CANCEL_REQUESTED", 11, before)
                else:
                    booking.update(status="CANCELLED", currentLevel=None)
                    self.record(booking, "CANCELLED", 11, before)
                return 200, booking
            if self.ids[role] != chain[level - 1]["approverId"]:
                return 403, {"code": "NOT_CURRENT_APPROVER"}
            if suffix == ":reject":
                booking.update(status="APPROVED" if cancellation else "REJECTED", currentLevel=None)
                chain[level - 1]["status"] = "REJECTED"
                self.record(booking, "CANCEL_REJECTED" if cancellation else "REJECTED", self.ids[role], before)
                return 200, booking
            chain[level - 1]["status"] = "APPROVED"
            if level < len(chain):
                booking.update(status=("CANCEL_PENDING_L" if cancellation else "PENDING_L") + str(level + 1), currentLevel=level + 1)
                chain[level]["status"] = "PENDING"
                chain[level]["deadlineAt"] = dt.datetime.now(dt.timezone.utc).isoformat()
            else:
                booking.update(status="CANCELLED" if cancellation else "APPROVED", currentLevel=None, syncStatus="SYNCED")
            self.record(booking, "CANCEL_APPROVED" if cancellation else "APPROVED", self.ids[role], before)
            if level == len(chain):
                ref = str(booking["bookingId"])
                if cancellation:
                    next(b for b in self.blocks if b["sourceRef"] == ref)["status"] = "RELEASED"
                elif f"M2_APPROVAL:{ref}:block" in self.receipts:
                    booking["status"] = "REJECTED"
                    self.record(booking, "SYNC_FAILED", None, "APPROVAL_PENDING_SYNC")
                    return 409, {"code": "ROOM_TIME_CONFLICT"}
                else:
                    self.blocks.append({"source": "M2_APPROVAL", "sourceRef": ref, "status": "ACTIVE",
                                        "timeFrom": booking["timeFrom"], "timeTo": booking["timeTo"]})
                    self.record(booking, "SYNC_CONFIRMED", None, "APPROVAL_PENDING_SYNC")
            return 200, booking
        if path.endswith("/tickets"):
            return 201, {"ticketId": self.ticket}
        if path.endswith(f"/tickets/{self.ticket}:start"):
            self.blocks.append({"source": "M3_MAINTENANCE", "sourceRef": str(self.ticket), "status": "ACTIVE",
                                "timeFrom": None, "timeTo": None})
        if path.endswith(f"/tickets/{self.ticket}:accept"):
            next(b for b in self.blocks if b["source"] == "M3_MAINTENANCE")["status"] = "RELEASED"
        if "/tickets/" in path:
            return 200, {}
        if path.endswith("/audit-events"):
            records = self.records[int(query["resourceId"][0])]
            return self.page([{"eventId": f"m2-room:record:{r['id']}", "service": "m2-room",
                               "resourceType": "ROOM_BOOKING", "resourceId": query["resourceId"][0],
                               "actorId": r["actorId"], "actorType": r["actorType"], "action": "ROOM_BOOKING_" + r["action"],
                               "before": {"status": r["fromStatus"]}, "after": {"status": r["toStatus"], "details": {}},
                               "occurredAt": r["occurredAt"], "requestId": request["headers"]["X-Request-Id"]} for r in records])
        if path.endswith("/messages"):
            return self.page([self.messages[query["bizKey"][0]]])
        if path.endswith("/inbox"):
            if role == "m2":
                return 403, {"code": "FORBIDDEN_MISSING_PERMISSION"}
            return self.page([m for m in self.messages.values() if m["recipients"][0]["userId"] == self.ids[role]])
        if "/inbox/" in path:
            return 200, {"messageId": path.split("/")[-2], "readAt": "2026-11-25T02:00:00Z"}
        if path.endswith("/compensations"):
            return self.page([]) if role == "admin" else (403, {"code": "FORBIDDEN_MISSING_PERMISSION"})
        return 404, {"code": "FIXTURE_UNHANDLED"}

    def active(self, query):
        start = query.get("from", [""])[0]
        return bool(self.reservations) or any(b["status"] == "ACTIVE" and
                                             (b["timeFrom"] is None or b["timeFrom"] == start) for b in self.blocks)

    def nodes(self, originals):
        return [{"level": level, "approverId": n["approverId"], "timeoutMinutes": n["timeoutMinutes"],
                 "status": "PENDING" if level == 1 else "NOT_STARTED",
                 **({"deadlineAt": dt.datetime.now(dt.timezone.utc).isoformat()} if level == 1 else {})}
                for level, n in enumerate(originals, 1)]


class WorkflowOrchestrationTests(unittest.TestCase):
    def test_req_x_011_complete_two_level_http_script_and_projections(self):
        state = WorkflowHttpState()
        with http_fixture(state.dispatch) as (origin, requests), redirect_stdout(io.StringIO()) as output:
            workflow = configured(origin)
            workflow.room_data = workflow.call("space", "/rooms/7", role="student")
            workflow.settings.update({role: {"username": role, "password": "fixture"}
                                      for role in ("approver1", "approver2")})
            workflow.approval()
            self.assertIn("M2_APPROVAL_PASSED", output.getvalue())
            self.assertEqual(["RELEASED", "RELEASED"], [b["status"] for b in state.blocks])
            self.assertEqual(1, sum(b["status"] == "REJECTED" for b in state.bookings.values()))
            self.assertTrue(any("/api/m2/v2/" in r["path"] for r in requests))
            self.assertFalse(any("/api/m2/v1/" in r["path"] for r in requests))
            self.assertTrue(any(r["path"] == "/api/d/space/v2/consumer/rooms/7" for r in requests))
            self.assertTrue(any("/api/d/space/v2/consumer/rooms/7/open-windows?" in r["path"] for r in requests))


if __name__ == "__main__":
    unittest.main()
