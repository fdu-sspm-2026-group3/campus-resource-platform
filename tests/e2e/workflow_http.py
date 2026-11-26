#!/usr/bin/env python3
"""REQ-X-011: real M2/M3 -> M1 chains; credentials enter through private files."""
import datetime as dt
from fractions import Fraction
import json
import ipaddress
import os
from pathlib import Path
import re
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


def rfc3339_seconds(value):
    matched = re.fullmatch(
        r"(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?([Zz]|[+-]\d{2}:\d{2})",
        value)
    require(matched is not None, "Invalid RFC3339 timestamp")
    year, month, day, hour, minute, second = map(int, matched.groups()[:6])
    fraction, offset = matched[7], matched[8]
    if offset.upper() == "Z":
        zone = dt.timezone.utc
    else:
        hours, minutes = int(offset[1:3]), int(offset[4:6])
        require(hours < 24 and minutes < 60, "Invalid RFC3339 offset")
        zone = dt.timezone(dt.timedelta(minutes=(hours * 60 + minutes) * (1 if offset[0] == "+" else -1)))
    whole = dt.datetime(year, month, day, hour, minute, second, tzinfo=zone)
    elapsed = whole.astimezone(dt.timezone.utc) - dt.datetime(1970, 1, 1, tzinfo=dt.timezone.utc)
    return Fraction(elapsed.days * 86400 + elapsed.seconds) + (
        Fraction(int(fraction), 10 ** len(fraction)) if fraction else 0)


def remaining_seconds(value, now=None):
    now = now if now is not None else dt.datetime.now(CAMPUS)
    require(now.tzinfo is not None, "Deadline clock must include timezone")
    return rfc3339_seconds(value) - rfc3339_seconds(now.isoformat())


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
        self.room_data = self.call("space", f"/rooms/{self.room}", role="student")
        self.configure()

    def endpoint(self, service):
        ports = {"m1": 28081, "m2": 28082, "m3": 28083, "identity": 28084, "space": 28085, "notify": 28086}
        prefix = "/api/d/" + service + "/v1" if service in ("identity", "space", "notify") else "/api/" + service + "/v1"
        if service == "m2":
            prefix = "/api/m2/v2"
        if service == "space":
            prefix = "/api/d/space/v2/consumer"
        value = self.settings.get("baseUrls", {}).get(service, f"http://localhost:{ports[service]}{prefix}")
        require(isinstance(value, str), "Unsafe E2E endpoint")
        url = urllib.parse.urlsplit(value)
        try:
            loopback = url.hostname == "localhost" or ipaddress.ip_address(url.hostname).is_loopback
        except (ValueError, TypeError):
            loopback = False
        valid_path = (url.path == "/api/d/space/v2/consumer" if service == "space"
                      else url.path.endswith(("/v1", "/v2")))
        require(url.scheme in ("http", "https") and url.hostname and not url.username and not url.password
                and not url.query and not url.fragment and valid_path
                and (url.scheme == "https" or loopback), "Unsafe E2E endpoint")
        require(service != "m2" or url.path.endswith("/v2"), "M2 E2E requires v2 endpoint")
        return value.rstrip("/")

    def call(self, service, path, *, role=None, method="GET", body=None, expected=(200,), key=None):
        endpoint = self.endpoint(service)
        trace = str(uuid.uuid4())
        headers = {"Content-Type": "application/json", "X-Request-Id": trace}
        if role:
            headers["Authorization"] = "Bearer " + self.actors[role]
        if role in ("m2", "m3"):
            headers["X-Caller-Service"] = "m2-room" if role == "m2" else "m3-ticket"
        if method != "GET":
            headers["Idempotency-Key"] = key or str(uuid.uuid4())
        request = urllib.request.Request(endpoint + path,
            headers=headers, data=None if body is None else json.dumps(body).encode(), method=method)
        # Do not redirect bearer credentials away from the explicitly configured endpoint.
        class NoRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, *_args, **_kwargs):
                return None

        try:
            with urllib.request.build_opener(NoRedirect).open(request, timeout=12) as response:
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
        self.max_minutes = value["value"]
        self.original_rules = self.call("m2", "/approval-rules", role="admin")["rules"]
        self.call("m2", "/approval-rules", role="admin", method="PUT", body={"rules": []})
        self.call("m2", f"/approval-flows/{self.room}", role="admin", method="PUT",
                  body={"approverId": self.ids["admin"]})

    def load_approvers(self):
        for role in ("approver1", "approver2"):
            credentials = self.settings.get(role)
            require(isinstance(credentials, dict), "Two real approver credentials required")
            result = self.call("identity", "/auth/login", method="POST", body={
                "username": credentials["username"], "password": credentials["password"], "channel": "WEB"})
            self.actors[role] = result["accessToken"]
            subject = self.call("identity", "/me", role=role)["id"]
            require(isinstance(subject, int) and subject > 0 and subject not in self.ids.values(),
                    "Distinct ordinary approver subjects required")
            self.ids[role] = subject
            for permission, wanted in (("ROOM_BOOKING_APPROVE", True), ("IDENTITY_MANAGE", False)):
                result = self.call("identity", "/authorize", role=role, method="POST", body={
                    "subjectId": subject, "permission": permission, "resource": {"roomId": self.room}})
                require(result["allowed"] is wanted, "Current " + permission + (" required" if wanted else " must be absent"))

    def wait_for(self, fetch, accepted, description, seconds=None):
        seconds = seconds if seconds is not None else self.settings.get("waitSeconds", 90)
        require(isinstance(seconds, (int, float)) and 0 < seconds <= 600, "Invalid E2E waitSeconds")
        poll = self.settings.get("pollSeconds", 1)
        require(isinstance(poll, (int, float)) and 0 < poll <= 5, "Invalid E2E pollSeconds")
        deadline = time.monotonic() + seconds
        while True:
            result = fetch()
            if accepted(result):
                return result
            require(time.monotonic() < deadline, description)
            time.sleep(min(poll, max(0, deadline - time.monotonic())))

    def detail(self, booking):
        return self.call("m2", f"/room-bookings/{booking}", role="student")

    def actual_room_type(self):
        value = self.room_data.get("type")
        require(isinstance(value, str) and bool(value.strip()), "Actual D-space room.type required for exact matching")
        return value

    def rule(self, purpose, priority, subjects, timeouts, *, room_type="ANY", minimum=60, maximum=60):
        require(1 <= len(subjects) == len(timeouts) <= 8, "Invalid script approval chain")
        return {"roomType": room_type, "purpose": purpose, "priority": priority,
                "minMinutes": minimum, "maxMinutes": maximum,
                "nodes": [{"approverId": subject, "timeoutMinutes": timeout}
                          for subject, timeout in zip(subjects, timeouts)]}

    def put_rules(self, rules):
        body, key = {"rules": rules}, str(uuid.uuid4())
        result = self.call("m2", "/approval-rules", role="admin", method="PUT", body=body, key=key)
        require(self.call("m2", "/approval-rules", role="admin", method="PUT", body=body, key=key) == result,
                "Rule receipt changed")
        require(result["rules"] == rules, "Configured rules differ from request")
        return result

    def has_block(self, booking):
        return any(b["source"] == "M2_APPROVAL" and b["sourceRef"] == str(booking) for b in self.blocks())

    def approve_chain(self, booking, roles, terminal="APPROVED"):
        for level, role in enumerate(roles, 1):
            result = self.call("m2", f"/room-bookings/{booking}:approve", role=role, method="POST",
                               body={}, expected=(200, 202, 409), key=(key := str(uuid.uuid4())))
            if level < len(roles):
                require(result["status"] == f"PENDING_L{level + 1}" and result["currentLevel"] == level + 1,
                        "Approval skipped a level")
                require(not self.has_block(booking), "Intermediate approval claimed the room")
            else:
                replay = self.call("m2", f"/room-bookings/{booking}:approve", role=role, method="POST",
                                   body={}, expected=(200, 202, 409), key=key)
                require(replay == result, "Final approval original receipt changed")
                if "code" in result:
                    require(terminal == "REJECTED" and result["code"] == "ROOM_TIME_CONFLICT",
                            "Final approval unexpected business error")
                if result.get("status") == "APPROVAL_PENDING_SYNC":
                    require(result.get("currentLevel") is None, "Pending sync still has an active approval level")
                self.wait_for(lambda: self.detail(booking),
                              lambda d: d["status"] == terminal and d["syncStatus"] == "SYNCED",
                              "Final approval did not confirm expected outcome")

    def durable_claim_conflict(self, booking):
        interval = (booking["timeFrom"], booking["timeTo"])
        seats = self.seats(interval)
        require(bool(seats), "Conflict test requires one real available seat")
        reservation = self.call("m1", "/reservations", role="student", method="POST", expected=(201,), body={
            "seatId": seats[0]["seatId"], "timeFrom": interval[0], "timeTo": interval[1]})
        body = {"roomId": self.room, "scope": "WHOLE_ROOM", "source": "M2_APPROVAL",
                "sourceRef": str(booking["bookingId"]), "timeFrom": interval[0], "timeTo": interval[1],
                "reason": "教室申请审批通过", "requestedBy": self.ids["approver2"]}
        key = "M2_APPROVAL:" + body["sourceRef"] + ":block"
        try:
            conflict = self.call("m1", "/room-blocks:claim", role="m2", method="POST", body=body, key=key, expected=(409,))
            require(conflict["code"] == "ROOM_TIME_CONFLICT", "M1 conflict must have the contracted business code")
            require(conflict["details"] == {"roomId": self.room, "sourceRef": body["sourceRef"]},
                    "M1 conflict identity differs")
            require(str(uuid.UUID(conflict["traceId"])) == conflict["traceId"], "M1 conflict trace is not UUID")
            require(self.call("m1", "/room-blocks:claim", role="m2", method="POST", body=body,
                              key=key, expected=(409,)) == conflict, "M1 negative receipt changed on replay")
        finally:
            self.call("m1", f"/reservations/{reservation['reservationId']}:cancel",
                      role="student", method="POST", body={})
        require(self.availability(interval)["bookable"], "Seat cancellation did not restore room availability")
        require(self.call("m1", "/room-blocks:claim", role="m2", method="POST", body=body,
                          key=key, expected=(409,)) == conflict, "Resource change reversed durable conflict")
        require(not self.has_block(booking["bookingId"]), "Negative claim created a room block")

    def snapshot(self, booking, subjects, timeouts, chain="approvalChain"):
        nodes = booking[chain]
        require([n["approverId"] for n in nodes] == list(subjects), "Original approver snapshot changed")
        require([n["timeoutMinutes"] for n in nodes] == list(timeouts), "Timeout snapshot changed")
        require([n["level"] for n in nodes] == list(range(1, len(subjects) + 1)), "Node order not continuous")
        current = booking.get("currentLevel")
        if current:
            active = nodes[current - 1]
            require(active["status"] == "PENDING" and bool(active.get("deadlineAt")), "Current node missing activation deadline")
            require(all(n["status"] == "NOT_STARTED" and not n.get("deadlineAt") for n in nodes[current:]),
                    "Later node activated early")

    def pages(self, service, path, *, role):
        result = []
        for page in range(100):
            response = self.call(service, path + ("&" if "?" in path else "?") +
                                 urllib.parse.urlencode({"page": page, "size": 100}), role=role)
            rows = response["items"]
            require(isinstance(rows, list) and len(rows) <= 100, "Invalid projection page")
            result.extend(rows)
            if len(result) >= response["total"]:
                return result
            require(bool(rows), "Projection ended before declared total")
        raise AssertionError("Projection exceeded 100 pages")

    def notification_projection(self, biz_key, role):
        path = "/messages?" + urllib.parse.urlencode({"bizKey": biz_key})
        rows = self.wait_for(lambda: self.pages("notify", path, role="admin"),
                             lambda rows: len(rows) == 1 and rows[0]["status"] == "SENT",
                             "Notification did not reach exactly one SENT record")
        message = rows[0]
        require(message["bizKey"] == biz_key and message["templateCode"] == "M2_WORKFLOW_EVENT",
                "Notification business identity differs")
        require(len(message["recipients"]) == 1 and message["recipients"][0]["userId"] == self.ids[role],
                "Notification recipient differs")
        require(isinstance(message["messageId"], str) and bool(message["messageId"].strip()),
                "Notification messageId must be a nonempty string")
        message_id = message["messageId"]
        inbox_path = "/inbox?unreadOnly=false"
        inbox = self.wait_for(lambda: self.pages("notify", inbox_path, role=role),
                              lambda rows: any(r["messageId"] == message_id and r["status"] == "SENT" for r in rows),
                              "Persistent notification absent in recipient inbox")
        item = next(r for r in inbox if r["messageId"] == message_id)
        require(bool(item.get("body")), "Inbox has no rendered body")
        require(not any(r["messageId"] == message_id for r in self.pages("notify", inbox_path, role="maintainer")),
                "Unrelated user's inbox leaked M2 notification")
        key = str(uuid.uuid4())
        read_path = "/inbox/" + urllib.parse.quote(message_id, safe="") + "/read"
        first = self.call("notify", read_path, role=role, method="PUT", key=key)
        require(first["messageId"] == message_id and bool(first["readAt"]), "Inbox read not persisted")
        require(self.call("notify", read_path, role=role, method="PUT", key=key) == first,
                "Repeated inbox read changed first readAt")

    def audit_projection(self, booking, records):
        expected = {"m2-room:record:" + str(r["id"]): r for r in records}
        path = "/audit-events?" + urllib.parse.urlencode({
            "service": "m2-room", "resourceType": "ROOM_BOOKING", "resourceId": str(booking)})
        rows = self.wait_for(lambda: self.pages("identity", path, role="admin"),
                             lambda rows: expected.keys() <= {r["eventId"] for r in rows},
                             "Centralized audit missing business records")
        require(len(rows) == len(expected) and len({r["eventId"] for r in rows}) == len(rows),
                "Audit events duplicated or disconnected from timeline")
        for event in rows:
            record = expected[event["eventId"]]
            require(event["service"] == "m2-room" and event["resourceType"] == "ROOM_BOOKING"
                    and event["resourceId"] == str(booking), "Audit resource identity differs")
            require(event["actorId"] == record["actorId"] and event["actorType"] == record["actorType"]
                    and event["action"] == "ROOM_BOOKING_" + record["action"], "Audit actor/action differs")
            require(event["before"].get("status") == record["fromStatus"]
                    and event["after"]["status"] == record["toStatus"]
                    and event["after"]["details"] == record.get("details", {}), "Audit transition differs")
            require(rfc3339_seconds(event["occurredAt"]) == rfc3339_seconds(record["occurredAt"]),
                    "Audit occurrence time differs")
            try:
                valid_uuid = str(uuid.UUID(event["requestId"])) == event["requestId"]
            except (ValueError, TypeError):
                valid_uuid = False
            require(valid_uuid, "Audit requestId is not UUID")

    def workflow_projections(self, booking):
        detail = self.detail(booking)
        records = self.call("m2", f"/room-bookings/{booking}/timeline", role="student")["records"]
        require(bool(records) and len({r["id"] for r in records}) == len(records), "Timeline empty or duplicated")
        self.audit_projection(booking, records)
        roles = {subject: role for role, subject in self.ids.items()}
        for record in records:
            key = "m2-room:record:" + str(record["id"])
            recipients = {detail["applicantId"]}
            status = record["toStatus"]
            if status.startswith(("PENDING_L", "CANCEL_PENDING_L")):
                chain = detail["cancellationChain"] if status.startswith("CANCEL_") else detail["approvalChain"]
                level = int(status.rsplit("L", 1)[1])
                node = chain[level - 1]
                recipients.add(node.get("assignedApproverId", node["approverId"]))
            for subject in recipients:
                require(subject in roles, "Notification recipient outside configured actual actors")
                self.notification_projection(key + ":user:" + str(subject), roles[subject])
        self.call("notify", "/inbox", role="m2", expected=(403,))
        self.call("m2", "/compensations", role="approver1", expected=(403,))

        def pending():
            rows = self.call("m2", "/compensations", role="admin")["items"]
            require(len(rows) < 200, "Compensation projection limit prevents exhaustive confirmation")
            return [r for r in rows if r["bookingId"] == booking]

        self.wait_for(pending, lambda rows: not rows, "Business outboxes remain pending or DEAD after projections")

    def wait_expiry(self, booking, terminal, chain, seconds):
        return self.wait_for(lambda: self.detail(booking),
                             lambda d: d["status"] == terminal and any(n["status"] == "EXPIRED" for n in d[chain]),
                             "Real scheduler did not expire active node",
                             seconds=float(max(1, seconds + self.settings.get("waitSeconds", 90))))

    def approval_timeout(self):
        self.load_approvers()
        self.actual_room_type()
        interval = self.free_intervals(1)[0]
        subjects = (self.ids["approver1"], self.ids["approver2"])
        self.put_rules([self.rule("ANY", 1, subjects, (1, 1))])
        expired = self.submit(interval)
        detail = self.detail(expired)
        deadline = detail["approvalChain"][0]["deadlineAt"]
        seconds = max(0, remaining_seconds(deadline))
        print(f"M2_TIMEOUT_WAIT bookingId={expired} deadline={deadline}", flush=True)
        self.wait_expiry(expired, "EXPIRED", "approvalChain", seconds)
        require(not self.has_block(expired), "Expired pending booking occupied room")
        approved = self.submit(interval)
        self.approve_chain(approved, ("approver1", "approver2"))
        self.call("m2", f"/room-bookings/{approved}:cancel", role="student", method="POST", body={})
        detail = self.detail(approved)
        deadline = detail["cancellationChain"][0]["deadlineAt"]
        print(f"M2_CANCEL_TIMEOUT_WAIT bookingId={approved} deadline={deadline}", flush=True)
        self.wait_expiry(approved, "APPROVED", "cancellationChain",
                         max(0, remaining_seconds(deadline)))
        require(self.block("M2_APPROVAL", approved)["status"] == "ACTIVE" and not self.seats(interval),
                "Cancellation timeout released approved occupancy")
        self.cancel_approved(approved, ("approver1", "approver2"))
        self.workflow_projections(expired)
        self.workflow_projections(approved)
        print(f"M2_REAL_TIMEOUT_PASSED expiredId={expired} cancelTimeoutId={approved}")

    def matching_cases(self, interval, purpose, subjects, timeouts):
        room_type = self.actual_room_type()
        winning = self.rule(purpose, 10, subjects, timeouts, room_type=room_type)
        self.put_rules([winning, winning])
        require(self.submit(interval, purpose, expected=(409,))["code"] == "APPROVAL_RULE_AMBIGUOUS",
                "Tied highest priority did not reject ambiguity")
        self.put_rules([self.rule("ANY", 1, subjects[:1], timeouts[:1], minimum=61, maximum=120)])
        require(self.submit(interval, purpose, expected=(409,))["code"] == "APPROVAL_CHAIN_NOT_CONFIGURED",
                "Duration outside inclusive range matched")
        rules = [self.rule("ANY", 1, subjects[1:], timeouts[1:]),
                 self.rule("ANY", 99, subjects[1:], timeouts[1:], room_type=room_type + "_E2E_NONMATCH"),
                 self.rule(purpose + "_NONMATCH", 98, subjects[1:], timeouts[1:], room_type=room_type),
                 self.rule("ANY", 97, subjects[1:], timeouts[1:], minimum=61, maximum=120), winning]
        version = self.put_rules(rules)["version"]
        booking = self.submit(interval, purpose)
        detail = self.detail(booking)
        require(detail["ruleVersion"] == version, "Wrong winning rule version")
        self.snapshot(detail, subjects, timeouts)
        self.call("m2", f"/room-bookings/{booking}:approve", role="approver2", method="POST", body={}, expected=(403,))
        self.call("m2", f"/room-bookings/{booking}:approve", role="admin", method="POST", body={}, expected=(403,))
        self.put_rules([self.rule("ANY", 1, subjects[1:], (9,))])
        self.snapshot(self.detail(booking), subjects, timeouts)
        require(self.detail(booking)["ruleVersion"] == version, "In-flight configuration version changed")
        fallback = self.submit(interval, purpose + "_FALLBACK")
        self.snapshot(self.detail(fallback), subjects[1:], (9,))
        self.call("m2", f"/room-bookings/{fallback}:cancel", role="student", method="POST", body={})
        return booking

    def maintenance_overlay(self, booking, interval):
        report = self.call("m3", "/tickets", role="student", method="POST", expected=(201,), body={
            "roomId": self.room, "category": "LIGHTING", "description": "M2撤销来源叠加真实HTTP测试",
            "contactPhone": "13800000000"})
        ticket = report["ticketId"]
        self.transition(ticket, "dispatch", "admin", {"assigneeId": self.ids["maintainer"]})
        self.transition(ticket, "start", "maintainer", {})
        self.await_block("M3_MAINTENANCE", ticket, "ACTIVE")
        self.cancel_approved(booking, ("approver1", "approver2"))
        require(self.block("M3_MAINTENANCE", ticket)["status"] == "ACTIVE" and not self.seats(interval),
                "M2 release removed independent maintenance source")
        self.transition(ticket, "complete", "maintainer", {"repairNote": "真实完成来源叠加验证"})
        self.transition(ticket, "accept", "student", {})
        self.await_block("M3_MAINTENANCE", ticket, "RELEASED")
        require(self.availability(interval)["bookable"] and self.seats(interval), "Both released sources did not restore availability")
        return ticket

    def approval(self):
        self.load_approvers()
        self.actual_room_type()
        intervals = self.free_intervals(2)
        subjects = (self.ids["approver1"], self.ids["approver2"])
        timeouts, purpose = (5, 7), "E2E_" + uuid.uuid4().hex
        booking = self.matching_cases(intervals[0], purpose, subjects, timeouts)
        self.approve_chain(booking, ("approver1", "approver2"))
        self.call("m2", f"/room-bookings/{booking}:cancel", role="student", method="POST", body={})
        self.snapshot(self.detail(booking), subjects, timeouts, "cancellationChain")
        self.call("m2", f"/room-bookings/{booking}:cancel", role="student", method="POST", body={}, expected=(409,))
        self.call("m2", f"/room-bookings/{booking}:reject", role="approver1", method="POST",
                  body={"reason": "拒绝撤销并保留原占用"})
        require(self.detail(booking)["status"] == "APPROVED" and self.block("M2_APPROVAL", booking)["status"] == "ACTIVE",
                "Cancellation rejection did not preserve occupancy")
        ticket = self.maintenance_overlay(booking, intervals[0])
        self.put_rules([self.rule("ANY", 1, subjects, timeouts)])
        conflicted = self.submit(intervals[1], purpose)
        self.durable_claim_conflict(self.detail(conflicted))
        self.approve_chain(conflicted, ("approver1", "approver2"), terminal="REJECTED")
        require(not self.has_block(conflicted), "Rejected durable conflict has a block")
        records = self.call("m2", f"/room-bookings/{conflicted}/timeline", role="student")["records"]
        require(any(r["action"] == "SYNC_FAILED" and r["actorType"] == "SYSTEM" for r in records),
                "Durable claim rejection has no system sync-failure record")
        self.workflow_projections(booking)
        self.workflow_projections(conflicted)
        print(f"M2_APPROVAL_PASSED bookingId={booking} conflictId={conflicted} overlayTicketId={ticket}")

    def cancel_approved(self, booking, roles):
        result = self.call("m2", f"/room-bookings/{booking}:cancel", role="student", method="POST", body={})
        require(result["status"] == "CANCEL_PENDING_L1" and result["currentLevel"] == 1,
                "Approved cancellation must enter its approval chain")
        for level, role in enumerate(roles, 1):
            require(self.block("M2_APPROVAL", booking)["status"] == "ACTIVE", "Cancellation released before final approval")
            result = self.call("m2", f"/room-bookings/{booking}:approve", role=role, method="POST", body={},
                               expected=(200, 202))
            if level < len(roles):
                require(result["status"] == f"CANCEL_PENDING_L{level + 1}"
                        and result["currentLevel"] == level + 1, "Cancellation skipped a level")
        self.wait_for(lambda: self.detail(booking),
                      lambda d: d["status"] == "CANCELLED" and d["syncStatus"] == "SYNCED",
                      "Cancellation release not confirmed")
        self.await_block("M2_APPROVAL", booking, "RELEASED")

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
                round_up = bool(start.minute or start.second or start.microsecond)
                start = start.replace(minute=0, second=0, microsecond=0) + (
                    dt.timedelta(hours=1) if round_up else dt.timedelta())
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
        return self.pages("m1", f"/room-blocks?roomId={self.room}", role="admin")

    def block(self, source, ref):
        matches = [row for row in self.blocks() if row["source"] == source and row["sourceRef"] == str(ref)]
        require(len(matches) == 1, f"Expected one {source} record for {ref}")
        return matches[0]

    def submit(self, interval, purpose="真实跨模块联调验收", expected=(201,)):
        body = {"roomId": self.room, "date": interval[0][:10], "timeFrom": interval[0], "timeTo": interval[1],
                "purpose": purpose, "expectedAttendees": 5, "contactPhone": "13800000000"}
        key = str(uuid.uuid4())
        booking = self.call("m2", "/room-bookings", role="student", method="POST", body=body,
                            expected=expected, key=key)
        if expected != (201,):
            return booking
        require(self.call("m2", "/room-bookings", role="student", method="POST", body=body,
                         expected=expected, key=key) == booking, "Submission receipt changed")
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
        require(rfc3339_seconds(block["timeFrom"]) == rfc3339_seconds(first[0])
                and rfc3339_seconds(block["timeTo"]) == rfc3339_seconds(first[1]),
                "Approval block does not match only its requested interval")
        require(not self.availability(first)["bookable"] and not self.seats(first), "Approved interval still bookable")
        require(self.seats(second) == before, "Approval affected another interval")
        self.cancel_approved(approved, ("admin",))
        require(self.availability(first)["bookable"] and self.seats(first), "Cancelled interval not restored")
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
        require(sys.argv[1] in ("m2", "m3", "approval", "approval-timeout"), "Unknown chain")
        try:
            getattr(workflow, sys.argv[1].replace("-", "_"))()
        finally:
            workflow.call("m2", "/approval-rules", role="admin", method="PUT", body={"rules": workflow.original_rules})
    except (Failure, AssertionError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
    except Exception as error:
        # Never dump responses, credentials, request objects or a secret-bearing traceback.
        print("E2E_FAILED type=" + type(error).__name__, file=sys.stderr)
        sys.exit(1)
