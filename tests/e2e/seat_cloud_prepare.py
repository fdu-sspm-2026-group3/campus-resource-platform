"""Public API preparation for isolated M1 acceptance; never deploys or edits DB."""
import datetime as dt
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import sys
import time
from urllib.parse import urlsplit
import uuid

from seat_closeout_support import Failure, instant, locked, operation, read_json, require, write_json

SERVICES = {"identity": "d-identity", "space": "d-space", "notify": "d-notify",
            "m1": "m1-seat", "m2": "m2-room", "m3": "m3-ticket"}
IDENTITY = "/api/d/identity/v1"
SPACE = "/api/d/space/v2"
ADMIN = ("SPACE_ADMIN", "IDENTITY_MANAGE", "SYSTEM_CONFIG_WRITE", "AUDIT_READ")
FORBIDDEN = (*ADMIN, "NOTIFY_ADMIN", "SEAT_VIOLATION_READ_ALL", "AUDIT_SUBMIT")


class Origin:
    def __init__(self, origins):
        require(set(origins) == set(SERVICES), "SIX_ORIGINS_REQUIRED")
        self.urls = {}
        for service, value in origins.items():
            url = urlsplit(value)
            try:
                local = url.hostname == "localhost" or ipaddress.ip_address(url.hostname).is_loopback
            except (ValueError, TypeError):
                local = url.hostname == "localhost"
            require(url.scheme in ("http", "https") and url.hostname
                    and not (url.username or url.password or url.query or url.fragment)
                    and url.path in ("", "/") and (url.scheme == "https" or local), "UNSAFE_ORIGIN")
            self.urls[service] = url

    def call(self, service, path, *, method="GET", body=None, token=None, caller=None,
             key=None, trace=None, expected=(200,)):
        url = self.urls[service]
        require(path.startswith("/") and ".." not in path, "INVALID_API_PATH")
        headers = {"Content-Type": "application/json", "X-Request-Id": trace or str(uuid.uuid4())}
        for name, value in (("Authorization", "Bearer " + token if token else None),
                            ("X-Caller-Service", caller), ("Idempotency-Key", key)):
            if value:
                headers[name] = value
        encoded = None if body is None else json.dumps(body).encode()
        for attempt in range(3):
            connection = None
            try:
                kind = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
                connection = kind(url.hostname, url.port, timeout=1)
                connection.connect()
                connection.sock.settimeout(3)
                connection.request(method, path, encoded, headers)
                response = connection.getresponse()
                raw = response.read(1_048_577)
                require(len(raw) <= 1_048_576, "RESPONSE_TOO_LARGE")
                if response.status >= 500 and (method == "GET" or key) and attempt < 2:
                    time.sleep(.1)
                    continue
                require(response.status in expected, "HTTP_" + service + "_" + str(response.status))
                return json.loads(raw) if raw else None
            except (OSError, http.client.HTTPException):
                if not (method == "GET" or key) or attempt == 2:
                    raise Failure("CONNECTION_FAILED") from None
                time.sleep(.1)
            except ValueError:
                raise Failure("INVALID_RESPONSE") from None
            finally:
                if connection:
                    connection.close()


def real_id(value):
    require(type(value) is int and value > 0, "REAL_ID_REQUIRED")
    return value


def prepare(source, output):
    require(source["environment"] == "test" and source["isolatedTest"] is True, "ISOLATED_TEST_REQUIRED")
    require(re.fullmatch(r"[0-9a-f]{40}", source["candidate"]), "IMMUTABLE_CANDIDATE_REQUIRED")
    start = instant(source["timeFrom"])
    require(start.minute == start.second == start.microsecond == 0, "HOUR_REQUIRED")
    api = Origin(source["origins"])
    for service in SERVICES:
        info = api.call(service, "/actuator/info")
        require(info["git"]["commit"]["id"] == source["candidate"] and info["build"]["version"],
                "CANDIDATE_MISMATCH")
    output = Path(output).absolute()
    signature = hashlib.sha256(json.dumps(source, sort_keys=True).encode()).hexdigest()
    journal = output / "prepare.journal"
    with locked(journal):
        if journal.exists():
            state = read_json(journal)
            require(state["sourceDigest"] == signature, "SOURCE_CHANGED")
        else:
            require(start - dt.datetime.now(dt.timezone.utc) >= dt.timedelta(minutes=5), "FUTURE_HOUR_REQUIRED")
            state = {"run": uuid.uuid4().hex, "sourceDigest": signature, "operations": {}, "credentials": {}}
        save = lambda: write_json(journal, state)
        save()
        tokens, ids, credentials = {}, {}, {}

        def login(role, value):
            credentials[role] = {key: value[key] for key in ("username", "password")}
            result = api.call("identity", IDENTITY + "/auth/login", method="POST",
                body={**credentials[role], "channel": "WEB"},
                **operation(state, save, "login:" + role + ":" + str(time.time_ns())))
            require(isinstance(result["accessToken"], str) and result["accessToken"], "LOGIN_REQUIRED")
            tokens[role] = result["accessToken"]
            ids[role] = real_id(api.call("identity", IDENTITY + "/me", token=tokens[role])["id"])

        def permission(role, code, allowed):
            result = api.call("identity", IDENTITY + "/authorize", method="POST",
                token=tokens[role], caller="m1-seat" if role == "service" else None,
                body={"subjectId": ids[role], "permission": code})
            require(result["allowed"] is allowed and isinstance(result["matchedRoles"], list),
                    "CURRENT_PERMISSION_REQUIRED")

        for role in ("admin", "student", "other"):
            login(role, read_json(source[role + "File"]))
        service = read_json(source["m1TokenFile"])
        require(service["environment"] == "test" and service["service"] == "m1-seat", "SERVICE_BINDING_MISMATCH")
        tokens["service"] = service["accessToken"]
        ids["service"] = real_id(api.call("identity", IDENTITY + "/me", token=tokens["service"],
                                        caller="m1-seat")["id"])
        require(len(set(ids.values())) == 4, "DISTINCT_REAL_IDENTITIES_REQUIRED")
        for code in ADMIN:
            permission("admin", code, True)
        permission("service", "AUDIT_SUBMIT", True)
        for role in ("student", "other"):
            permission(role, "SEAT_BOOK", True)
            for code in FORBIDDEN:
                permission(role, code, False)
        user = api.call("identity", IDENTITY + f"/admin/users/{ids['student']}", token=tokens["admin"])
        roles = api.call("identity", IDENTITY + "/admin/roles?page=0&size=100", token=tokens["admin"])
        require(roles["total"] <= 100 and user["enabled"] is True and user["roleIds"], "ORDINARY_ROLE_REQUIRED")
        catalog = {real_id(row["id"]): row for row in roles["items"]}
        require(all(role in catalog and catalog[role]["serviceOwned"] is False for role in user["roleIds"]),
                "SERVICE_ROLE_FORBIDDEN")

        def write(service, path, body, label, expected=(201,)):
            op = operation(state, save, label)
            result = api.call(service, path, method="POST", body=body, token=tokens["admin"],
                              expected=expected, key=op["key"], trace=op["trace"])
            if "response" in op:
                require(op["response"] == result, "RECEIPT_CHANGED")
            op["response"] = result
            save()
            return result

        for role in ("seat", "device"):
            if role not in state["credentials"]:
                state["credentials"][role] = {"username": f"test-m1-{state['run'][:12]}-{role}",
                                               "password": secrets.token_urlsafe(32)}
                save()
            value = state["credentials"][role]
            created = write("identity", IDENTITY + "/admin/users",
                {**value, "displayName": f"test M1 {role} acceptance", "departmentId": None,
                 "enabled": True, "roleIds": user["roleIds"]}, "user:" + role)
            login(role, value)
            require(ids[role] == real_id(created["id"]) and ids[role] not in
                    [value for key, value in ids.items() if key != role], "CREATED_IDENTITY_MISMATCH")
            permission(role, "SEAT_BOOK", True)
            for code in FORBIDDEN:
                permission(role, code, False)
        hashes = source["existingDeviceHashes"]
        require(isinstance(hashes, dict) and all(re.fullmatch(r"[1-9][0-9]*", key)
                and isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value)
                for key, value in hashes.items()) and len(set(hashes.values())) == len(hashes), "INVALID_DEVICE_HASHES")
        rooms = api.call("space", SPACE + "/consumer/rooms", token=tokens["student"])
        require(isinstance(rooms, list) and rooms, "EXISTING_VISIBLE_ROOM_REQUIRED")
        name = "test-M1-" + state["run"][:12]
        windows = [{"dayOfWeek": day, "windows": [{"from": "00:00", "to": "24:00"}]} for day in range(1, 8)]
        room = write("space", SPACE + "/rooms", {"name": name, "location": "isolated test M1 acceptance",
            "departmentId": None, "capacity": 4, "floor": 1, "visibility": "CAMPUS", "roomType": "GENERAL",
            "weeklyOpenWindows": windows, "openWindowExceptions": []}, "room")
        room_id = real_id(room["roomId"])
        require(room["active"] is True and room["name"] == name and room["visibility"] == "CAMPUS"
                and room["roomType"] == "GENERAL" and room["departmentId"] is None, "ROOM_RECEIPT_INVALID")
        candidates = sorted(real_id(row["roomId"]) for row in rooms if row["active"] and row["roomId"] != room_id)
        require(candidates, "DISTINCT_VISIBLE_ROOM_REQUIRED")
        rules = api.call("space", SPACE + f"/rooms/{room_id}/opening-rules", token=tokens["admin"])
        require(rules == {"weeklyOpenWindows": windows, "openWindowExceptions": []}, "OPENING_RULES_CHANGED")
        items = [{"seatNo": f"{name}-{n:02d}", "powerSocketType": "FIXED"} for n in range(1, 5)]
        seats = write("space", SPACE + f"/rooms/{room_id}/seats:batch", {"seats": items}, "seats")
        require(len(seats) == 4 and {row["seatNo"] for row in seats} == {row["seatNo"] for row in items}
                and all(row["roomId"] == room_id and row["active"] for row in seats)
                and len({real_id(row["seatId"]) for row in seats}) == 4, "SEAT_RECEIPT_INVALID")
        seats = sorted(seats, key=lambda row: row["seatNo"])
        urls = {key: value.rstrip("/") + suffix for key, value in source["origins"].items()
                for suffix in ({ "identity": IDENTITY, "space": SPACE + "/consumer",
                    "notify": "/api/d/notify/v1", "m1": "/api/m1/v1"}.get(key),) if suffix}
        common = {"environment": "test", "roomId": room_id, "timeFrom": source["timeFrom"],
                  "other": credentials["other"]}
        write_json(output / "seat.settings", {**common, "testConfigExclusive": True, "urls": urls,
            "seatId": seats[0]["seatId"], "admin": credentials["admin"], "student": credentials["seat"],
            "m1TokenFile": source["m1TokenFile"], "auditResourceType": "SEAT_RESERVATION",
            "auditAction": "SEAT_RESERVATION_VIOLATED"})
        write_json(output / "device.settings", {**common, "testDeviceExclusive": True,
            "urls": {key: urls[key] for key in ("identity", "m1")}, "wrongRoomId": candidates[0],
            "seatId": seats[1]["seatId"], "student": credentials["device"],
            "deviceTokenFile": str(output / "device")})
        if not (output / "device-hashes").exists():
            write_json(output / "device-hashes", hashes)
        report = {"status": "READY_FOR_DEVICE_ISSUE", "candidate": source["candidate"], "roomId": room_id,
            "seatIds": [row["seatId"] for row in seats], "wrongRoomId": candidates[0], "timeFrom": source["timeFrom"],
            "testUserIds": {role: ids[role] for role in ("seat", "device")},
            "deviceOperationId": state["run"], "output": str(output)}
        write_json(output / "prepared.report", report)
        return report


def main():
    try:
        result = prepare(read_json(os.environ.get("SEAT_PREPARE_SOURCE")), os.environ["SEAT_PREPARE_OUTPUT"])
        print(json.dumps(result))
        return 0
    except Failure as error:
        print(str(error), file=sys.stderr)
        return 1
    except (OSError, KeyError, TypeError, ValueError, AttributeError):
        print("INVALID_PREPARE_SETTINGS_OR_RESPONSE", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
