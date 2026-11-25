"""M1 business acceptance uses public HTTP only; time gates use the real wall clock."""
import datetime as dt
from urllib.parse import urlencode

from seat_closeout_support import (CAMPUS, Pending, audit_proof, cancelled, change_config, delivery,
    gate, instant, operation, poll, read_json, require, restore_configs)


class Runner:
    def __init__(self, settings, state, save, http, now=None, poll_seconds=20):
        self.settings, self.state, self.save, self.http = settings, state, save, http
        self.now = now or (lambda: dt.datetime.now(CAMPUS))
        self.poll_seconds = poll_seconds
        self.tokens, self.ids = {}, {}

    def call(self, service, path, *, role="student", **options):
        if role:
            options["token"] = self.tokens[role]
        if role == "service":
            options["caller"] = "m1-seat"
        return self.http.call(service, path, **options)

    def authenticate(self):
        for role in ("admin", "student", "other"):
            credentials = self.settings[role]
            login = self.http.call("identity", "/auth/login", method="POST",
                body={"username": credentials["username"], "password": credentials["password"], "channel": "WEB"},
                **operation(self.state, self.save, "login:" + role + ":" + str(self.now().timestamp())))
            require(isinstance(login["accessToken"], str) and login["accessToken"], "LOGIN_TOKEN_MISSING")
            self.tokens[role] = login["accessToken"]
            self.ids[role] = self.call("identity", "/me", role=role)["id"]
        token = read_json(self.settings["m1TokenFile"])
        require(token["environment"] == "test" and token["service"] == "m1-seat", "SERVICE_BINDING_MISMATCH")
        self.tokens["service"] = token["accessToken"]
        self.ids["service"] = self.call("identity", "/me", role="service")["id"]
        require(all(type(value) is int and value > 0 for value in self.ids.values())
                and len(set(self.ids.values())) == 4, "DISTINCT_REAL_IDENTITIES_REQUIRED")
        if "identities" in self.state:
            require(self.ids == self.state["identities"], "ACTOR_IDENTITY_CHANGED")
        self.state["identities"] = dict(self.ids)
        self.save()
        for role, permissions in {"admin": ("SYSTEM_CONFIG_WRITE", "AUDIT_READ"),
                                  "student": ("SEAT_BOOK",), "other": ("SEAT_BOOK",),
                                  "service": ("AUDIT_SUBMIT",)}.items():
            for permission in permissions:
                self.permission(role, permission, True)
        for role in ("student", "other"):
            for permission in ("SYSTEM_CONFIG_WRITE", "AUDIT_READ", "NOTIFY_ADMIN", "SEAT_VIOLATION_READ_ALL"):
                self.permission(role, permission, False)

    def permission(self, role, permission, allowed):
        result = self.call("identity", "/authorize", role=role, method="POST",
                           body={"subjectId": self.ids[role], "permission": permission})
        require(result["allowed"] is allowed and isinstance(result["matchedRoles"], list), "CURRENT_PERMISSION_REQUIRED")

    def wait(self, check):
        return poll(check, seconds=self.poll_seconds)

    def next_phase(self, phase):
        self.state["phase"] = phase
        self.save()

    def config(self, name, value, label):
        return change_config(self.call, self.state, self.save, "m1." + name, value, label)

    def interval(self):
        return urlencode({"from": self.state["plan"]["timeFrom"], "to": self.state["plan"]["timeTo"]})

    def free_seats(self):
        return self.call("m1", f"/rooms/{self.settings['roomId']}/available-seats?" + self.interval())

    def create(self, name):
        op = operation(self.state, self.save, "create:" + name)
        body = {"seatId": self.state["seatId"], "timeFrom": self.state["plan"]["timeFrom"],
                "timeTo": self.state["plan"]["timeTo"]}
        result = self.call("m1", "/reservations", method="POST", body=body, expected=(201,),
                           key=op["key"], trace=op["trace"])
        replay = self.call("m1", "/reservations", method="POST", body=body, expected=(201,),
                           key=op["key"], trace=op["trace"])
        require(result == replay and result["status"] == "RESERVED"
                and result["roomId"] == self.settings["roomId"] and result["seatId"] == body["seatId"]
                and instant(result["timeFrom"]) == instant(body["timeFrom"])
                and instant(result["timeTo"]) == instant(body["timeTo"])
                and instant(result["checkinDeadline"]) == instant(self.state["plan"]["oldExpiry"]), "CREATION_RECEIPT_CHANGED")
        if name in self.state:
            require(result == self.state[name], "CREATION_RECEIPT_CHANGED")
        self.state[name] = result
        self.save()
        return result

    def message(self, reservation, kind):
        suffix = "violated" if kind == "VIOLATED" else "remind-" + kind.lower()
        key = f"m1:reservation:{reservation}:" + suffix
        page = self.call("notify", "/messages?" + urlencode({"bizKey": key, "page": 0, "size": 20}), role="service")
        if page["total"] == 0:
            require(page["items"] == [], "MESSAGE_PAGE_INVALID")
            return None
        require(page["total"] == 1 and len(page["items"]) == 1, "MESSAGE_NOT_UNIQUE")
        row = page["items"][0]
        template = "SEAT_VIOLATED" if kind == "VIOLATED" else "SEAT_REMIND_" + kind
        require(row["bizKey"] == key and row["templateCode"] == template, "MESSAGE_CORRELATION_INVALID")
        return self.call("notify", "/messages/" + row["messageId"], role="service")

    def inbox(self, role="student"):
        rows, page = [], 0
        while page < 100:
            result = self.call("notify", f"/inbox?page={page}&size=100", role=role)
            rows.extend(result["items"])
            if len(rows) >= result["total"]:
                return rows
            require(result["items"], "INBOX_PAGE_INVALID")
            page += 1
        require(False, "INBOX_TOO_LARGE")

    def scheduled(self, reservation, due):
        row = self.message(reservation, "BEFORE")
        if not row:
            return None
        require(row["status"] == "SCHEDULED" and not row.get("sentAt")
                and instant(row["scheduledAt"]) == instant(due), "EXPECTED_FUTURE_SCHEDULE")
        return row

    def negative_checks(self, reservation, message_id):
        for suffix, method in (("", "GET"), (":cancel", "POST")):
            options = operation(self.state, self.save, "denied-cancel") if method == "POST" else {}
            self.call("m1", f"/reservations/{reservation}" + suffix, role="other", method=method,
                      body={} if method == "POST" else None, expected=(404,), **options)
        self.call("m1", "/reservations?" + urlencode({"userId": self.ids["student"]}), role="other", expected=(403,))
        self.call("m1", "/violations?" + urlencode({"userId": self.ids["student"]}), role="other", expected=(403,))
        self.call("m1", f"/rooms/{self.settings['roomId']}/checkin-code", expected=(401, 403))
        self.call("notify", "/messages/" + message_id, role="other", expected=(403,))
        self.call("notify", "/messages?" + urlencode({"recipientUserId": self.ids["student"]}), role="other", expected=(403,))
        self.call("notify", "/messages/" + message_id, role="other", method="DELETE", expected=(403,),
                  **operation(self.state, self.save, "denied-notify-cancel"))
        self.call("notify", "/inbox/" + message_id + "/read", role="other", method="PUT", expected=(404,),
                  **operation(self.state, self.save, "denied-read"))
        self.call("notify", "/inbox", role="service", expected=(403,))
        self.call("identity", "/audit-events", expected=(403,))
        self.call("identity", "/configs/m1.checkin.window-minutes", method="PUT", body={"value": 3},
                  expected=(403,), **operation(self.state, self.save, "denied-config"))

    def cancel_booking(self, reservation, label):
        op = operation(self.state, self.save, label)
        response = self.call("m1", f"/reservations/{reservation}:cancel", method="POST", body={},
                             key=op["key"], trace=op["trace"])
        require(response["status"] == "CANCELLED", "RESERVATION_NOT_CANCELLED")

    def prepare(self):
        if self.state["phase"] != "prepare":
            return
        require(instant(self.state["plan"]["cancelBefore"]) > self.now() + dt.timedelta(seconds=30),
                "PREPARATION_WINDOW_MISSED")
        self.authenticate()
        room = self.call("space", f"/rooms/{self.settings['roomId']}")
        require(room["roomId"] == self.settings["roomId"], "ROOM_ID_MISMATCH")
        self.config("remind.before-minutes", 2, "setup-before")
        self.config("remind.grace-minutes", 1, "setup-grace")
        self.config("checkin.window-minutes", 3, "setup-window")
        if "seatId" not in self.state:
            seats = self.free_seats()
            requested = self.settings.get("seatId")
            candidates = [row for row in seats if requested is None or row["seatId"] == requested]
            require(candidates, "AVAILABLE_REAL_SEAT_REQUIRED")
            self.state["seatId"] = min(row["seatId"] for row in candidates)
            self.save()
        first = self.create("cancelReservation")
        if "cancelMessageId" not in self.state:
            scheduled = self.wait(lambda: self.scheduled(first["reservationId"], self.state["plan"]["cancelBefore"]))
            self.state["cancelMessageId"] = scheduled["messageId"]
            self.save()
        self.negative_checks(first["reservationId"], self.state["cancelMessageId"])
        self.cancel_booking(first["reservationId"], "cancel-first")
        def remote_cancelled():
            row = self.message(first["reservationId"], "BEFORE")
            if row["status"] != "CANCELLED":
                require(row["status"] == "SCHEDULED", "CANCELLED_MESSAGE_DELIVERED")
                return None
            cancelled(row, self.inbox(), self.state["cancelMessageId"])
            return row
        self.wait(remote_cancelled)
        self.config("remind.before-minutes", 1, "changed-before")
        second = self.create("liveReservation")
        require(second["reservationId"] != first["reservationId"], "RESERVATIONS_NOT_DISTINCT")
        row = self.wait(lambda: self.scheduled(second["reservationId"], self.state["plan"]["before"]))
        self.state["liveBeforeMessageId"] = row["messageId"]
        self.state["evidence"]["prepared"] = {"cancelledMessageId": self.state["cancelMessageId"],
                                             "liveMessageId": row["messageId"], "scheduleChanged": True}
        self.next_phase("before")

    def cancel_proof(self):
        row = self.message(self.state["cancelReservation"]["reservationId"], "BEFORE")
        cancelled(row, self.inbox(), self.state["cancelMessageId"])

    def sent_proof(self, kind, scheduled=None):
        row = self.message(self.state["liveReservation"]["reservationId"], kind)
        if not row or row["status"] == "SCHEDULED":
            return None
        booking = self.state["liveReservation"]
        proof = delivery(row, self.inbox(), self.ids["student"], booking["roomName"], booking["seatNo"], scheduled)
        require(not any(item["messageId"] == row["messageId"] for item in self.inbox("other")), "INBOX_LEAKED")
        return proof

    def before(self):
        if self.state["phase"] != "before":
            require("before" in self.state["evidence"], "PREVIOUS_PHASE_REQUIRED")
            return
        gate(self.state["plan"], "before", self.now())
        self.authenticate()
        self.cancel_proof()
        proof = self.wait(lambda: self.sent_proof("BEFORE", self.state["plan"]["before"]))
        gate(self.state["plan"], "before", self.now())
        require(proof["messageId"] == self.state["liveBeforeMessageId"], "MESSAGE_ID_CHANGED")
        self.state["evidence"]["before"] = proof
        self.next_phase("grace")

    def grace(self):
        if self.state["phase"] != "grace":
            require("grace" in self.state["evidence"], "PREVIOUS_PHASE_REQUIRED")
            return
        gate(self.state["plan"], "grace", self.now())
        self.authenticate()
        proof = self.wait(lambda: self.sent_proof("GRACE", self.state["plan"]["grace"]))
        gate(self.state["plan"], "grace", self.now())
        self.state["evidence"]["grace"] = proof
        self.save()
        current = self.call("m1", f"/reservations/{self.state['liveReservation']['reservationId']}")
        require(current["status"] == "RESERVED", "EXPIRED_BEFORE_CONFIG_CHANGE")
        self.config("checkin.window-minutes", 2, "changed-window")
        self.next_phase("expire")

    def expiry_proof(self):
        reservation = self.state["liveReservation"]["reservationId"]
        current = self.call("m1", f"/reservations/{reservation}")
        if current["status"] == "RESERVED":
            return None
        require(current["status"] == "VIOLATED", "RESERVATION_NOT_VIOLATED")
        page = self.call("m1", "/violations?page=0&size=100")
        require(page["total"] <= 100, "USE_CLEAN_TEST_STUDENT")
        violations = [row for row in page["items"] if row["reservationId"] == reservation]
        require(len(violations) == 1 and violations[0]["userId"] == self.ids["student"]
                and violations[0]["reason"] == "CHECKIN_TIMEOUT", "VIOLATION_NOT_UNIQUE")
        require(any(row["seatId"] == self.state["seatId"] for row in self.free_seats()), "VIOLATED_SEAT_NOT_RELEASED")
        proof = self.sent_proof("VIOLATED")
        if not proof:
            return None
        require(instant(proof["sentAt"]) < instant(self.state["plan"]["oldExpiry"]), "CURRENT_CONFIG_NOT_PROVEN")
        self.state["evidence"]["violated"] = proof
        self.save()
        return proof

    def expire(self):
        if self.state["phase"] == "complete":
            return
        require(self.state["phase"] == "expire", "PREVIOUS_PHASE_REQUIRED")
        # The expiry proof must be recorded before the old deadline; audit may arrive later.
        if "violated" not in self.state["evidence"]:
            gate(self.state["plan"], "expire", self.now())
        self.authenticate()
        self.cancel_proof()
        if "violated" not in self.state["evidence"]:
            self.wait(self.expiry_proof)
        reservation = self.state["liveReservation"]["reservationId"]
        resource, action = self.settings["auditResourceType"], self.settings["auditAction"]
        require(resource and resource != "ROOM_BLOCK" and action, "RESERVATION_AUDIT_CONTRACT_REQUIRED")
        def audit():
            page = self.call("identity", "/audit-events?" + urlencode({"service": "m1-seat",
                "resourceType": resource, "resourceId": str(reservation), "page": 0, "size": 100}), role="admin")
            if page["total"] == 0:
                return None
            require(page["total"] <= 100, "AUDIT_PAGE_TOO_LARGE")
            return audit_proof(page["items"], reservation, resource, action)
        event = self.wait(audit)
        require(audit() == event, "AUDIT_EVENT_CHANGED")
        self.state["evidence"]["audit"] = event
        self.next_phase("complete")

    def restore(self):
        self.authenticate()
        for name in ("cancelReservation", "liveReservation"):
            if name not in self.state and "create:" + name in self.state["operations"]:
                # Same key retrieves the original result, including acceptance before a lost response.
                self.create(name)
            if name not in self.state:
                continue
            rid = self.state[name]["reservationId"]
            current = self.call("m1", f"/reservations/{rid}")
            if current["status"] == "RESERVED":
                self.cancel_booking(rid, "cleanup:" + name)
        restore_configs(self.call, self.state, self.save)
        self.state["restored"] = True
        if self.state["phase"] != "complete":
            self.next_phase("aborted")
        self.save()
