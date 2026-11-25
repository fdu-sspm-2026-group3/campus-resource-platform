#!/usr/bin/env python3
"""REQ-X-011: real M2/M3 -> M1 chains; credentials enter through private files."""
import datetime as dt
import json
import os
from pathlib import Path
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from identity_secret_files import Failure, read_json

CAMPUS = dt.timezone(dt.timedelta(hours=8))


def require(condition, message):
    if not condition:
        raise AssertionError(message)


class Workflow:
    def __init__(self, environment):
        require(environment == "test", "Business E2E requires isolated test environment")
        self.settings = read_json(os.environ.get("E2E_ACTORS_FILE"))
        self.room = self.settings["roomId"]
        require(isinstance(self.room, int) and self.room > 0, "Actual roomId required")
        self.actors = {}
        for role in ("admin", "student", "maintainer"):
            credentials = self.settings[role]
            response = self.call("identity", "/auth/login", method="POST", body={
                "username": credentials["username"], "password": credentials["password"], "channel": "WEB"})
            self.actors[role] = response["accessToken"]
        self.ids = {role: self.call("identity", "/me", role=role)["id"] for role in self.actors}
        require(len(set(self.ids.values())) == 3, "Three distinct ordinary actors required")
        for service in ("m2", "m3"):
            token = read_json(self.settings[service + "TokenFile"])
            require(token["environment"] == "test", "Service credential environment mismatch")
            require(token["service"] == ("m2-room" if service == "m2" else "m3-ticket"),
                    "Service credential binding mismatch")
            self.actors[service] = token["accessToken"]
        self.call("space", f"/rooms/{self.room}", role="student")
        self.configure()

    def call(self, service, path, *, role=None, method="GET", body=None, expected=(200,), key=None):
        ports = {"m1": 28081, "m2": 28082, "m3": 28083, "identity": 28084, "space": 28085, "notify": 28086}
        prefix = "/api/d/" + service + "/v1" if service in ("identity", "space", "notify") else "/api/" + service + "/v1"
        trace = str(uuid.uuid4())
        headers = {"Content-Type": "application/json", "X-Request-Id": trace}
        if role:
            headers["Authorization"] = "Bearer " + self.actors[role]
        if role in ("m2", "m3"):
            headers["X-Caller-Service"] = "m2-room" if role == "m2" else "m3-ticket"
        if method != "GET":
            headers["Idempotency-Key"] = key or str(uuid.uuid4())
        request = urllib.request.Request("http://localhost:" + str(ports[service]) + prefix + path,
            headers=headers, data=None if body is None else json.dumps(body).encode(), method=method)
        try:
            with urllib.request.urlopen(request, timeout=12) as response:
                status, raw = response.status, response.read(1_048_577)
        except urllib.error.HTTPError as response:
            status, raw = response.code, response.read(1_048_577)
        require(status in expected,
                f"{method} {service}{path} expected={expected} actual={status} traceId={trace}")
        require(len(raw) <= 1_048_576, "Response too large")
        return json.loads(raw) if raw else None

    def configure(self):
        key = "m2.room." + str(self.room) + ".max-booking-minutes"
        value = self.call("identity", "/configs/" + key, role="admin")
        require(value["value"] >= 60, "Confirmed room duration not initialized")
        self.call("m2", f"/approval-flows/{self.room}", role="admin", method="PUT",
                  body={"approverId": self.ids["admin"]})

    def query(self, interval):
        return urllib.parse.urlencode({"roomId": self.room, "from": interval[0], "to": interval[1]})

    def availability(self, interval):
        return self.call("m1", "/availability-check?" + self.query(interval), role="m2")

    def free_intervals(self, count):
        result = []
        today = dt.datetime.now(CAMPUS).date()
        for offset in range(1, 15):
            date = today + dt.timedelta(days=offset)
            windows = self.call("space", f"/rooms/{self.room}/open-windows?date={date}", role="student")
            for window in windows["windows"]:
                start = dt.datetime.combine(date, dt.time.fromisoformat(window["from"]), CAMPUS)
                end = (dt.datetime.combine(date + dt.timedelta(days=1), dt.time(), CAMPUS)
                       if window["to"] == "24:00" else
                       dt.datetime.combine(date, dt.time.fromisoformat(window["to"]), CAMPUS))
                start = start.replace(minute=0, second=0, microsecond=0) + (
                    dt.timedelta(hours=1) if start.minute or start.second else dt.timedelta())
                while start + dt.timedelta(hours=1) <= end:
                    interval = (start.isoformat(), (start + dt.timedelta(hours=1)).isoformat())
                    if interval not in result and self.availability(interval)["bookable"]:
                        result.append(interval)
                        if len(result) == count:
                            return result
                    start += dt.timedelta(hours=1)
        raise AssertionError("No free confirmed open intervals for E2E")

    def seats(self, interval):
        query = urllib.parse.urlencode({"from": interval[0], "to": interval[1]})
        return self.call("m1", f"/rooms/{self.room}/available-seats?" + query, role="student")

    def blocks(self):
        return self.call("m1", f"/room-blocks?roomId={self.room}&page=0&size=100", role="admin")["items"]

    def block(self, source, ref):
        matches = [row for row in self.blocks() if row["source"] == source and row["sourceRef"] == str(ref)]
        require(len(matches) == 1, f"Expected one {source} record for {ref}")
        return matches[0]

    def submit(self, interval):
        body = {"roomId": self.room, "date": interval[0][:10], "timeFrom": interval[0], "timeTo": interval[1],
                "purpose": "真实跨模块联调验收", "expectedAttendees": 5, "contactPhone": "13800000000"}
        key = str(uuid.uuid4())
        booking = self.call("m2", "/room-bookings", role="student", method="POST", body=body,
                            expected=(201,), key=key)
        require(self.call("m2", "/room-bookings", role="student", method="POST", body=body,
                         expected=(201,), key=key) == booking, "Submission receipt changed")
        require("contactPhone" not in booking, "Contact leaked in booking response")
        require(booking["applicantId"] == self.ids["student"], "Applicant must come from JWT")
        return booking["bookingId"]

    def approve(self, booking):
        result = self.call("m2", f"/room-bookings/{booking}:approve", role="admin", method="POST",
                           body={"opinion": "真实跨模块审批"}, expected=(200, 202))
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            detail = self.call("m2", f"/room-bookings/{booking}", role="student")
            if detail["syncStatus"] == "SYNCED":
                require(detail["status"] == "APPROVED", "Approval status incorrect")
                return
            time.sleep(1)
        raise AssertionError("M2 writeback did not reach SYNCED")

    def m2(self):
        first, second = self.free_intervals(2)
        before = self.seats(second)
        require(before, "No available seats in comparison interval")
        rejected = self.submit(first)
        self.call("m2", f"/room-bookings/{rejected}:reject", role="student", method="POST",
                  body={"reason": "缺少指定审批资格"}, expected=(403,))
        self.call("m2", f"/room-bookings/{rejected}:reject", role="admin", method="POST",
                  body={"reason": "测试驳回申请原因"})
        require(not any(row["sourceRef"] == str(rejected) and row["source"] == "M2_APPROVAL"
                        for row in self.blocks()), "Rejected pending booking created a block")
        cancelled = self.submit(first)
        self.call("m2", f"/room-bookings/{cancelled}:cancel", role="student", method="POST", body={})
        require(not any(row["sourceRef"] == str(cancelled) and row["source"] == "M2_APPROVAL"
                        for row in self.blocks()), "Cancelled pending booking created a block")
        approved = self.submit(first)
        self.approve(approved)
        block = self.block("M2_APPROVAL", approved)
        require(block["status"] == "ACTIVE", "Approval block is not active")
        require(dt.datetime.fromisoformat(block["timeFrom"]) == dt.datetime.fromisoformat(first[0])
                and dt.datetime.fromisoformat(block["timeTo"]) == dt.datetime.fromisoformat(first[1]),
                "Approval block does not match only its requested interval")
        require(not self.availability(first)["bookable"] and not self.seats(first), "Approved interval still bookable")
        require(self.seats(second) == before, "Approval affected another interval")
        self.call("m2", f"/room-bookings/{approved}:cancel", role="student", method="POST", body={}, expected=(409,))
        require(self.block("M2_APPROVAL", approved)["status"] == "ACTIVE", "Illegal cancel released approved booking")
        timeline = self.call("m2", f"/room-bookings/{approved}/timeline", role="student")
        require(timeline["records"], "Approval timeline is empty")
        print(f"M2_CHAIN_PASSED bookingId={approved} rejectedId={rejected} cancelledId={cancelled}")

    def transition(self, ticket, action, role, body=None):
        return self.call("m3", f"/tickets/{ticket}:{action}", role=role, method="POST",
                         body=body, expected=(200, 202))

    def await_block(self, source, ref, status):
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            rows = [row for row in self.blocks() if row["source"] == source and row["sourceRef"] == str(ref)]
            if len(rows) == 1 and rows[0]["status"] == status:
                return rows[0]
            time.sleep(1)
        raise AssertionError(f"{source} {ref} did not reach {status}")

    def notifications(self, ticket):
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            rows = self.call("notify", "/messages?page=0&size=100", role="admin")["items"]
            relevant = [row for row in rows if row["bizKey"].startswith(f"M3_NOTIFY:{ticket}:")]
            assigned = [row for row in relevant if row["templateCode"] == "TICKET_ASSIGNED"]
            results = [row for row in relevant if row["templateCode"] == "TICKET_ACCEPTANCE_RESULT"]
            if len(assigned) == 1 and len(results) == 2 and all(row["status"] == "SENT" for row in assigned + results):
                require(assigned[0]["recipients"][0]["userId"] == self.ids["maintainer"], "Assigned notification wrong recipient")
                require(all(row["recipients"][0]["userId"] == self.ids["student"] for row in results),
                        "Acceptance notification wrong reporter")
                require(len({row["bizKey"] for row in results}) == 2, "Acceptance event keys collided")
                require(all(row["channel"] == "LOG" for row in assigned + results), "Unexpected demo delivery channel")
                return
            time.sleep(1)
        raise AssertionError("New M3 event notifications did not reach exactly three SENT LOG records")

    def m3(self):
        free, overlap = self.free_intervals(2)
        before = self.seats(free)
        require(before, "No seats before maintenance")
        booking = self.submit(overlap)
        self.approve(booking)
        report = {"roomId": self.room, "category": "LIGHTING", "description": "照明设施真实集成测试故障",
                  "contactPhone": "13800000000"}
        key = str(uuid.uuid4())
        created = self.call("m3", "/tickets", role="student", method="POST", body=report, expected=(201,), key=key)
        ticket = created["ticketId"]
        replay = self.call("m3", "/tickets", role="student", method="POST", body=report, expected=(201,), key=key)
        require(replay["ticketId"] == ticket and replay["alreadyProcessed"], "Report duplicated")
        self.call("m3", f"/tickets/{ticket}:dispatch", role="student", method="POST",
                  body={"assigneeId": self.ids["maintainer"]}, expected=(403,))
        self.transition(ticket, "dispatch", "admin", {"assigneeId": self.ids["maintainer"]})
        self.call("m3", f"/tickets/{ticket}:start", role="student", method="POST", body={}, expected=(403,))
        self.transition(ticket, "start", "maintainer", {})
        block = self.await_block("M3_MAINTENANCE", ticket, "ACTIVE")
        require(block["timeFrom"] is None and block["timeTo"] is None, "Maintenance must be indefinite")
        require(not self.seats(free), "Seats still available during maintenance")
        self.transition(ticket, "complete", "maintainer", {"repairNote": "真实维修完成照明设施"})
        self.transition(ticket, "reject", "student", {"reason": "仍有照明故障需要返修"})
        require(self.block("M3_MAINTENANCE", ticket)["status"] == "ACTIVE", "Rejection released maintenance")
        self.transition(ticket, "complete", "maintainer", {"repairNote": "返修完成照明设施复验"})
        self.transition(ticket, "accept", "student", {})
        self.await_block("M3_MAINTENANCE", ticket, "RELEASED")
        require(self.seats(free) == before, "Seats not restored after acceptance")
        require(not self.seats(overlap) and self.block("M2_APPROVAL", booking)["status"] == "ACTIVE",
                "M3 release incorrectly removed another source")
        timeline = self.call("m3", f"/tickets/{ticket}/timeline", role="student")
        require(timeline["currentStatus"] == "ACCEPTED" and len(timeline["records"]) >= 7, "Timeline lost transitions")
        self.notifications(ticket)
        print(f"M3_CHAIN_PASSED ticketId={ticket} independentM2BookingId={booking}")


if __name__ == "__main__":
    try:
        workflow = Workflow(sys.argv[2])
        require(sys.argv[1] in ("m2", "m3"), "Unknown chain")
        getattr(workflow, sys.argv[1])()
    except (Failure, AssertionError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
    except Exception as error:
        # Never dump responses, credentials, request objects or a secret-bearing traceback.
        print("E2E_FAILED type=" + type(error).__name__, file=sys.stderr)
        sys.exit(1)
