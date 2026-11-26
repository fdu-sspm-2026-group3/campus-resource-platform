"""Socket fixture for operator-tool tests; never cloud M1/identity evidence."""
import datetime as dt
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
from urllib.parse import parse_qs, urlsplit

from seat_closeout_support import CAMPUS, instant


class Fixture:
    def __init__(self):
        self.now = dt.datetime(2026, 11, 25, 13, 50, tzinfo=CAMPUS)
        self.old, self.new = "a" * 64, "b" * 64
        self.active = self.old
        self.tokens = {"student": "fixture.jwt.student", "other": "fixture.jwt.other"}
        self.calls, self.receipts, self.bookings = [], {}, {}
        self.codes, self.dropped, self.reject_old = {}, False, True
        self.denied_permission, self.changed_identity, self.duplicate_checkin = False, False, False
        self.server_error, self.accept_wrong_user, self.bad_code_shape = False, False, False
        fixture = self
        class Handler(BaseHTTPRequestHandler):
            def handle_call(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"null")
                status, result = fixture.respond(self.command, self.path, dict(self.headers), body)
                if fixture.dropped and self.path.endswith("/checkins") and status == 200:
                    fixture.dropped = False
                    self.connection.shutdown(2)
                    self.connection.close()
                    return
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(json.dumps(result).encode())
            do_GET = do_POST = handle_call
            def log_message(self, *args):
                pass
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever)
        self.thread.start()
        base = f"http://127.0.0.1:{self.server.server_port}"
        self.urls = {"identity": base + "/api/d/identity/v1", "m1": base + "/api/m1/v1"}

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    @staticmethod
    def error(status, code):
        return status, {"code": code, "message": "private fixture detail", "traceId": "fixture"}

    def respond(self, method, target, headers, body):
        path, query = urlsplit(target).path, parse_qs(urlsplit(target).query)
        bearer = headers.get("Authorization", "").removeprefix("Bearer ")
        role = next((key for key, token in self.tokens.items() if token == bearer), None)
        self.calls.append((method, path, headers, body))
        if path.endswith("/auth/login"):
            return 200, {"accessToken": self.tokens[body["username"]]}
        if path.endswith("/me"):
            return 200, {"id": (93 if self.changed_identity else 91) if role == "student" else 92}
        if path.endswith("/authorize"):
            return 200, {"allowed": not self.denied_permission, "matchedRoles": [], "reason": "CURRENT"}
        if path.endswith("/checkin-code"):
            if not self.active or bearer != self.active:
                return self.error(401, "UNAUTHENTICATED")
            if path.split("/")[-2] != "7":
                return self.error(403, "FORBIDDEN_MISSING_PERMISSION")
            today = self.now.date()
            if today not in self.codes:
                self.codes[today] = f"{len(self.codes) + 1:012x}"
            return 200, {"roomId": 7, "date": str(today), "code": "bad" if self.bad_code_shape else self.codes[today],
                "expiresAt": dt.datetime.combine(today + dt.timedelta(days=1), dt.time(), CAMPUS).isoformat()}
        if not role:
            return self.error(401, "UNAUTHENTICATED")
        if path.endswith("/rooms"):
            return 200, [{"roomId": 7}, {"roomId": 8}]
        if path.endswith("/available-seats"):
            return 200, [{"seatId": 21, "roomId": 7}]
        key = (role, headers.get("Idempotency-Key"))
        if path.endswith("/reservations") and method == "POST":
            if key not in self.receipts:
                rid = len(self.bookings) + 1
                row = {**body, "reservationId": rid, "status": "RESERVED", "roomId": 7,
                    "checkinDeadline": (instant(body["timeFrom"]) + dt.timedelta(minutes=15)).isoformat()}
                self.bookings[rid] = row
                self.receipts[key] = dict(row)
            return 201, self.receipts[key]
        if "/reservations/" in path:
            rid = int(path.rsplit("/", 1)[1].split(":")[0])
            row = self.bookings[rid]
            if role == "other":
                return self.error(404, "RESOURCE_NOT_FOUND")
            if path.endswith(":cancel"):
                row["status"] = "CANCELLED"
            return 200, dict(row)
        if path.endswith("/checkins"):
            if self.server_error:
                return self.error(503, "UPSTREAM_UNAVAILABLE")
            row = self.bookings[body["reservationId"]]
            if role == "other" and not self.accept_wrong_user:
                return self.error(404, "RESOURCE_NOT_FOUND")
            if key in self.receipts:
                saved_body, response = self.receipts[key]
                if body != saved_body:
                    return self.error(409, "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY")
                return 200, dict(response)
            if body["code"] not in self.codes.values():
                return self.error(409, "CHECKIN_CODE_INVALID")
            if self.reject_old and body["code"] != self.codes.get(self.now.date()):
                return self.error(409, "CHECKIN_CODE_INVALID")
            if self.now < instant(row["timeFrom"]):
                return self.error(409, "CONFLICT")
            if row["status"] == "RESERVED" and self.now >= instant(row["checkinDeadline"]):
                return self.error(409, "CHECKIN_WINDOW_EXPIRED")
            already = row["status"] == "CHECKED_IN"
            if not already or self.duplicate_checkin:
                row["checkedInAt"] = self.now.isoformat()
            row["status"] = "CHECKED_IN"
            result = {"reservationId": row["reservationId"], "status": "CHECKED_IN",
                      "checkedInAt": row["checkedInAt"], "alreadyApplied": already}
            self.receipts[key] = (dict(body), dict(result))
            return 200, result
        return self.error(404, "RESOURCE_NOT_FOUND")
