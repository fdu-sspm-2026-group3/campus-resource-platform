"""Public API only; no issuer, database, clock override, deployment, or audit submit."""
import datetime as dt
import re
from urllib.parse import urlencode

from identity_secret_files import path_checked
from seat_closeout_support import CAMPUS, Http, Pending, exact, operation, require


class Runner:
    def __init__(self, settings, state, save, now=None):
        self.settings, self.state, self.save = settings, state, save
        self.http = Http(settings["urls"])
        self.now = now or (lambda: dt.datetime.now(CAMPUS))
        self.tokens, self.ids = {}, {}

    def call(self, path, role="student", **options):
        return self.http.call("m1", path, token=self.tokens.get(role), **options)

    def auth(self):
        for role in ("student", "other"):
            credentials = self.settings[role]
            login = self.http.call("identity", "/auth/login", method="POST",
                body={**credentials, "channel": "WEB"},
                **operation(self.state, self.save, "login:" + role + ":" + str(self.now().timestamp())))
            token = login["accessToken"]
            require(isinstance(token, str) and re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", token),
                    "REAL_LOGIN_JWT_REQUIRED")
            self.tokens[role] = token
            identity = self.http.call("identity", "/me", token=token)
            self.ids[role] = identity["id"]
            require(type(identity["id"]) is int and identity["id"] > 0, "REAL_IDENTITY_REQUIRED")
            allowed = self.http.call("identity", "/authorize", token=token, method="POST",
                body={"subjectId": identity["id"], "permission": "SEAT_BOOK"})
            require(allowed["allowed"] is True and isinstance(allowed["matchedRoles"], list), "CURRENT_SEAT_BOOK_REQUIRED")
        require(self.ids["student"] != self.ids["other"], "DISTINCT_REAL_IDENTITIES_REQUIRED")
        if "identities" in self.state:
            require(self.state["identities"] == self.ids, "ACTOR_IDENTITY_CHANGED")
        self.state["identities"] = dict(self.ids)
        self.save()

    def device(self):
        path = path_checked(self.settings["deviceTokenFile"])
        require(path.stat().st_nlink == 1 and path.stat().st_size <= 256, "PRIVATE_DEVICE_FILE_REQUIRED")
        token = path.read_text().strip()
        require(re.fullmatch(r"[0-9a-f]{64}", token), "INDEPENDENT_DEVICE_TOKEN_REQUIRED")
        return token

    def code(self, token, room=None, expected=(200,)):
        room = self.settings["roomId"] if room is None else room
        result = self.http.call("m1", f"/rooms/{room}/checkin-code", token=token, expected=expected)
        if expected != (200,):
            return result
        today = self.now().astimezone(CAMPUS).date()
        require(result["roomId"] == room and result["date"] == str(today)
                and re.fullmatch(r"[0-9a-f]{12}", result["code"])
                and exact(result["expiresAt"]) == exact(dt.datetime.combine(
                    today + dt.timedelta(days=1), dt.time(), CAMPUS)), "DAILY_CODE_INVALID")
        return result

    def proof(self, phase, value):
        self.state["evidence"][phase] = value
        self.save()

    def times(self, name):
        prefix = "rolloverTime" if name == "daily" else "time"
        return self.state["plan"][prefix + "From"], self.state["plan"][prefix + "To"]

    def create(self, name):
        start, end = self.times(name)
        context = self.state.setdefault("creation", {})
        if name not in context:
            seats = self.call(f"/rooms/{self.settings['roomId']}/available-seats?" +
                              urlencode({"from": start, "to": end}))
            requested = self.settings.get("seatId")
            candidates = [row for row in seats if requested is None or row["seatId"] == requested]
            require(candidates and all(row["roomId"] == self.settings["roomId"] for row in candidates),
                    "AVAILABLE_REAL_SEAT_REQUIRED")
            context[name] = {"seatId": min(row["seatId"] for row in candidates), "timeFrom": start, "timeTo": end}
            self.save()
        body = context[name]
        result = self.call("/reservations", method="POST", body=body, expected=(201,),
                           **operation(self.state, self.save, "create:" + name))
        require(result["status"] == "RESERVED" and result["roomId"] == self.settings["roomId"]
                and result["seatId"] == body["seatId"] and type(result["reservationId"]) is int
                and result["reservationId"] > 0 and exact(result["timeFrom"]) == exact(start)
                and exact(result["timeTo"]) == exact(end), "CREATION_RECEIPT_INVALID")
        if name in self.state["bookings"]:
            require(result == self.state["bookings"][name], "CREATION_RECEIPT_CHANGED")
        self.state["bookings"][name] = result
        self.save()
        return result

    def post(self, reservation, code, label, expected=(200,), role="student"):
        return self.call("/checkins", role=role, method="POST", expected=expected,
            body={"reservationId": reservation, "code": code}, **operation(self.state, self.save, label))

    def denied(self, result, code):
        require(result.get("code") == code, "EXPECTED_DENIAL_CODE_REQUIRED")

    def gates(self, name):
        start = self.times(name)[0]
        if exact(self.now()) < exact(start):
            raise Pending(start)
        require(exact(self.now()) < exact(self.times(name)[1]), "CHECKIN_OBSERVATION_WINDOW_MISSED")
        if name in self.state["bookings"]:
            deadline = min(exact(self.state["bookings"][name]["checkinDeadline"]), exact(self.times(name)[1]))
            require(exact(self.now()) < deadline, "CHECKIN_OBSERVATION_WINDOW_MISSED")

    def prepare(self):
        if "prepared" in self.state["evidence"]:
            return
        require(exact(self.now() + dt.timedelta(seconds=30)) < exact(self.times("initial")[0]), "PREPARATION_WINDOW_MISSED")
        token = self.device()
        self.auth()
        start, end = self.times("initial")
        rooms = self.call("/rooms?" + urlencode({"from": start, "to": end}))
        require({self.settings["roomId"], self.settings["wrongRoomId"]} <= {row["roomId"] for row in rooms},
                "VISIBLE_REAL_ROOMS_REQUIRED")
        self.denied(self.code(None, expected=(401,)), "UNAUTHENTICATED")
        self.denied(self.code(self.tokens["student"], expected=(401,)), "UNAUTHENTICATED")
        self.denied(self.code(token, self.settings["wrongRoomId"], (403,)), "FORBIDDEN_MISSING_PERMISSION")
        old = self.code(token)
        require(self.code(token) == old, "DAILY_CODE_CHANGED_WITHIN_DAY")
        self.state["oldDevice"], self.state["oldCode"] = token, old
        self.save()
        booking = self.create("initial")
        require(self.create("initial") == booking, "CREATION_RECEIPT_CHANGED")
        self.proof("prepared", {"deviceSeparated": True, "boundRoom": self.settings["roomId"]})

    def check(self, name, code):
        rid = self.state["bookings"][name]["reservationId"]
        self.denied(self.post(rid, code, "wrong-owner:" + name, (404,), "other"), "RESOURCE_NOT_FOUND")
        self.denied(self.post(rid, code, "device-checkin:" + name, (401,), "device"), "UNAUTHENTICATED")
        first = self.post(rid, code, "check:" + name)
        require(first["reservationId"] == rid and first["status"] == "CHECKED_IN"
                and type(first["alreadyApplied"]) is bool, "CHECKIN_RESULT_INVALID")
        require(first == self.post(rid, code, "check:" + name), "CHECKIN_RECEIPT_CHANGED")
        self.denied(self.post(rid, "invalid-checkin-code", "check:" + name, (409,)),
                    "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY")
        repeat = self.post(rid, code, "repeat:" + name)
        require(repeat["reservationId"] == rid and repeat["status"] == "CHECKED_IN"
                and repeat["alreadyApplied"] is True and repeat["checkedInAt"] == first["checkedInAt"],
                "CHECKIN_REPEATED_TIMESTAMP")
        checked = exact(first["checkedInAt"])
        booking = self.state["bookings"][name]
        require(exact(booking["timeFrom"]) <= checked < min(exact(booking["checkinDeadline"]),
                exact(booking["timeTo"])), "CHECKIN_TIMESTAMP_OUTSIDE_WINDOW")
        current = self.call(f"/reservations/{rid}")
        require(current["status"] == "CHECKED_IN", "CHECKIN_NOT_PERSISTED")
        self.denied(self.call(f"/reservations/{rid}", role="other", expected=(404,)), "RESOURCE_NOT_FOUND")
        return first

    def checkin(self):
        if "checkin" in self.state["evidence"]:
            return
        self.gates("initial")
        require("prepared" in self.state["evidence"], "PREVIOUS_PHASE_REQUIRED")
        self.auth()
        self.tokens["device"] = self.device()
        current = self.code(self.tokens["device"])
        require(current == self.state["oldCode"], "CODE_CHANGED_BEFORE_INITIAL_CHECKIN")
        self.proof("checkin", self.check("initial", current["code"]))

    def rotate(self):
        require("checkin" in self.state["evidence"], "PREVIOUS_PHASE_REQUIRED")
        require(exact(self.now()) < exact(self.state["oldCode"]["expiresAt"]), "ROTATION_MUST_BE_SAME_DAY")
        token = self.device()
        require(token != self.state["oldDevice"], "NEW_DEVICE_TOKEN_REQUIRED")
        self.denied(self.code(self.state["oldDevice"], expected=(401,)), "UNAUTHENTICATED")
        current = self.code(token)
        require(current == self.state["oldCode"], "DEVICE_ROTATION_MUST_NOT_ROTATE_DAILY_CODE")
        self.denied(self.code(token, self.settings["wrongRoomId"], (403,)), "FORBIDDEN_MISSING_PERMISSION")
        self.state["newDevice"] = token
        self.proof("rotate", {"oldDeviceStatus": 401, "dailyCodeChanged": False})

    def rollover(self):
        self.gates("daily")
        require("checkin" in self.state["evidence"] and "rotate" in self.state["evidence"],
                "PREVIOUS_PHASE_REQUIRED")
        if "rollover" in self.state["evidence"]:
            return
        self.auth()
        token = self.device()
        require(token == self.state["newDevice"], "DEVICE_CHANGED_EXTERNALLY")
        self.tokens["device"] = token
        current = self.code(token)
        # An active device after an early revoke invalidates that old observation.
        self.state["evidence"].pop("revoke", None)
        self.save()
        require(exact(self.state["oldCode"]["expiresAt"]) <= exact(self.now())
                and current["date"] != self.state["oldCode"]["date"]
                and current["code"] != self.state["oldCode"]["code"], "REAL_DAILY_ROTATION_REQUIRED")
        booking = self.create("daily")
        self.gates("daily")
        require(booking["reservationId"] != self.state["bookings"]["initial"]["reservationId"],
                "FRESH_RESERVATION_REQUIRED")
        old = self.post(booking["reservationId"], self.state["oldCode"]["code"], "old-daily-code", (409,))
        self.denied(old, "CHECKIN_CODE_INVALID")
        result = self.check("daily", current["code"])
        self.proof("rollover", {"oldCodeStatus": 409, "oldCodeError": old["code"],
                                "date": current["date"], "checkedInAt": result["checkedInAt"]})

    def revoke(self):
        require("rotate" in self.state["evidence"], "PREVIOUS_PHASE_REQUIRED")
        for name in ("oldDevice", "newDevice"):
            self.denied(self.code(self.state[name], expected=(401,)), "UNAUTHENTICATED")
        self.proof("revoke", {"oldDeviceStatus": 401, "newDeviceStatus": 401})

    def cleanup(self):
        self.auth()
        for name in list(self.state.get("creation", {})):
            if name not in self.state["bookings"]:
                self.create(name)
            rid = self.state["bookings"][name]["reservationId"]
            current = self.call(f"/reservations/{rid}")
            if current["status"] in ("RESERVED", "CHECKED_IN"):
                response = self.call(f"/reservations/{rid}:cancel", method="POST", body={},
                                     **operation(self.state, self.save, "cleanup:" + name))
                require(response["status"] == "CANCELLED", "CLEANUP_NOT_CANCELLED")
        self.state["cleaned"] = True
        self.save()
