"""Test-only, resumable inbox/preference acceptance; sends one LOG notification by stable key."""
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit
import uuid

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "scripts"))
sys.path.insert(0, str(ROOT / "scripts" / "contracts"))
from identity_secret_files import Failure, TOKEN_FORMAT, locked, path_checked, read_json, write_json
from document import load, operations
from validation import audit, validate

PREFIXES = {"identity": "/api/d/identity/v1", "notify": "/api/d/notify/v1"}


def require(value, code):
    if not value:
        raise Failure(code)


def private(value, write=False):
    path = path_checked(value, write=write)
    require(not path.exists() or path.stat().st_nlink == 1, "HARDLINK_NOT_ALLOWED")
    return path


class Http:
    def __init__(self, urls):
        self.urls = {}
        require(set(urls) == set(PREFIXES), "ENDPOINTS_REQUIRED")
        for name, value in urls.items():
            parsed = urlsplit(value)
            try:
                loopback = parsed.hostname == "localhost" or ipaddress.ip_address(parsed.hostname).is_loopback
            except (ValueError, TypeError):
                loopback = parsed.hostname == "localhost"
            require(parsed.scheme in ("http", "https") and parsed.hostname
                    and not (parsed.username or parsed.password or parsed.query or parsed.fragment)
                    and parsed.path.rstrip("/") == PREFIXES[name]
                    and (parsed.scheme == "https" or loopback), "UNSAFE_ENDPOINT")
            self.urls[name] = parsed
        contracts = list((ROOT / "contracts").glob("d-notify*"))
        require(len(contracts) == 1, "UNIQUE_NOTIFY_CONTRACT_REQUIRED")
        self.operations = operations(load(contracts[0]))

    def call(self, name, path, headers=None, method="GET", body=None, expected=(200,), schema=None):
        url = self.urls[name]
        require(path.startswith("/") and not path.startswith("//"), "INVALID_PATH")
        data = None if body is None else json.dumps(body, allow_nan=False).encode()
        headers = {**(headers or {}), "Content-Type": "application/json"}
        connection = None
        try:
            kind = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
            connection = kind(url.hostname, url.port, timeout=1)
            connection.connect()
            connection.sock.settimeout(3)
            target = path if path == "/actuator/info" else url.path.rstrip("/") + path
            connection.request(method, target, data, headers)
            response = connection.getresponse()
            raw = response.read(1_048_577)
            require(len(raw) <= 1_048_576, "RESPONSE_TOO_LARGE")
            require(response.status in expected, "HTTP_" + name.upper() + "_" + str(response.status))
            media = response.getheader("Content-Type", "").split(";")[0].strip().lower()
            require(media == "application/json" or media.startswith("application/") and media.endswith("+json"),
                    "JSON_REQUIRED")
            value = json.loads(raw)
            if schema:
                operation = self.operations[(schema, method.lower())]
                responses = operation["responses"]
                entry = responses.get(str(response.status), responses.get(response.status))
                require(entry is not None, "STATUS_NOT_IN_CONTRACT")
                definition = entry["content"]["application/json"]["schema"]
                require(not audit(definition) and not validate(value, definition), "NOTIFY_SCHEMA_MISMATCH")
            return value
        except (OSError, http.client.HTTPException, ValueError):
            raise Failure("HTTP_NOT_COMPLETED") from None
        finally:
            if connection:
                connection.close()


class Runner:
    def __init__(self, settings, state, save, http):
        self.settings, self.state, self.save, self.http = settings, state, save, http
        self.headers, self.ids = {}, {}

    def authenticate(self):
        info = self.http.call("notify", "/actuator/info")
        require(info["service"] == "d-notify" and info["git"]["commit"]["id"] == self.settings["expectedCommit"],
                "RUNNING_COMMIT_MISMATCH")
        for role in ("student", "other"):
            item = self.settings[role]
            headers = read_json(private(item["headersFile"]))
            require(set(headers) == {"Authorization"} and isinstance(headers["Authorization"], str)
                    and headers["Authorization"].startswith("Bearer ")
                    and TOKEN_FORMAT.fullmatch(headers["Authorization"][7:]), "USER_TOKEN_REQUIRED")
            self.headers[role] = headers
            profile = self.http.call("identity", "/me", headers)
            require(profile["id"] == item["userId"] and type(profile["id"]) is int
                    and isinstance(profile["permissions"], list), "CURRENT_USER_MISMATCH")
            self.ids[role] = profile["id"]
        token = read_json(private(self.settings["serviceTokenFile"]))
        require(token["environment"] == "test" and token["service"] == "m1-seat"
                and TOKEN_FORMAT.fullmatch(token["accessToken"]), "TEST_SERVICE_TOKEN_REQUIRED")
        self.headers["service"] = {"Authorization": "Bearer " + token["accessToken"], "X-Caller-Service": "m1-seat"}
        profile = self.http.call("identity", "/me", self.headers["service"])
        require(type(profile["id"]) is int and profile["id"] > 0
                and ("id" not in token or profile["id"] == token["id"]), "CURRENT_SERVICE_MISMATCH")
        require(len({profile["id"], *self.ids.values()}) == 3, "DISTINCT_IDENTITIES_REQUIRED")
        decision = self.http.call("identity", "/authorize", self.headers["service"], method="POST",
                                  body={"subjectId": profile["id"], "permission": "AUDIT_SUBMIT"})
        require(decision["allowed"] is True and isinstance(decision["matchedRoles"], list),
                "CURRENT_SERVICE_PERMISSION_REQUIRED")

    def op(self, label):
        if label not in self.state["operations"]:
            self.state["operations"][label] = {"key": str(uuid.uuid4()), "trace": str(uuid.uuid4())}
            self.save()
        return self.state["operations"][label]

    def call(self, path, role="student", method="GET", body=None, label=None, expected=(200,), schema=None):
        headers = dict(self.headers[role])
        if label:
            op = self.op(label)
            headers.update({"Idempotency-Key": op["key"], "X-Request-Id": op["trace"]})
        return self.http.call("notify", path, headers, method, body, expected, schema or path.split("?")[0])

    def inbox(self, role="student", unread=False):
        rows = []
        for page in range(100):
            result = self.call(f"/inbox?page={page}&size=100&unreadOnly={'true' if unread else 'false'}", role, schema="/inbox")
            require(result["page"] == page and result["size"] == 100, "INBOX_PAGE_INVALID")
            rows.extend(result["items"])
            if len(rows) >= result["total"]:
                require(len(rows) == result["total"], "INBOX_PAGE_INVALID")
                return rows
            require(result["items"], "INBOX_PAGE_INVALID")
        raise Failure("INBOX_LIMIT_EXCEEDED")

    def order(self, role="student"):
        return self.call("/preferences", role)["channels"]

    def change(self, label, order):
        record = self.state["preferences"]
        op = self.op(label)
        if "receipt" in op:
            return op["receipt"]
        if "order" not in op:
            op["order"] = order
            self.save()
        require(op["order"] == order and self.order() in (record["last"], order), "PREFERENCE_CHANGED_EXTERNALLY")
        result = self.call("/preferences", method="PUT", body={"channels": order}, label=label)
        require(result["channels"] == order and self.order() == order, "PREFERENCE_RECEIPT_MISMATCH")
        record["last"] = order
        op["receipt"] = result
        self.save()
        return result

    def restore(self):
        if "preferences" not in self.state:
            self.state["phase"] = "restored"
            self.save()
            return
        record = self.state["preferences"]
        current = self.order()
        pending = [op["order"] for op in self.state["operations"].values() if "order" in op and "receipt" not in op]
        require(current in [record["last"], record["original"], *pending], "PREFERENCE_CHANGED_EXTERNALLY")
        record["last"] = current
        self.save()
        self.change("restore", record["original"])
        require(self.order() == record["original"], "PREFERENCE_NOT_RESTORED")
        self.state["phase"] = "complete" if self.state.get("verified") else "restored"
        self.save()

    def run(self):
        if self.state["phase"] == "restore":
            self.restore()
            return
        if self.state["phase"] in ("complete", "restored"):
            if "preferences" in self.state:
                require(self.order() == self.state["preferences"]["original"], "PREFERENCE_CHANGED_EXTERNALLY")
            return
        if "preferences" not in self.state:
            self.state["preferences"] = {"original": self.order(), "last": self.order(), "other": self.order("other")}
            self.save()
        template = self.call("/templates/SEAT_REMIND_BEFORE", "service", schema="/templates/{templateCode}")
        require(template["enabled"] and template["code"] == "SEAT_REMIND_BEFORE"
                and set(template["variables"]) == {"roomName", "seatNo", "timeFrom", "timeTo"}, "TEST_TEMPLATE_REQUIRED")
        op = self.op("message")
        marker = "通知验收测试-" + self.state["run"]
        body = {"bizKey": op["key"], "templateCode": "SEAT_REMIND_BEFORE", "channel": "LOG",
                "recipients": [{"userId": self.ids["student"]}],
                "variables": {"roomName": marker, "seatNo": "仅测试", "timeFrom": "测试开始", "timeTo": "测试结束"}}
        message = self.call("/messages", "service", "POST", body, "message", (200, 202))
        replay = self.call("/messages", "service", "POST", body, "message", (200,))
        require(message == replay and message["status"] == "SENT" and message["channel"] == "LOG"
                and message["recipients"] == body["recipients"] and marker in message["subject"] + message["body"],
                "LOG_RECEIPT_INVALID")
        if "messageId" in self.state:
            require(message["messageId"] == self.state["messageId"], "MESSAGE_ID_CHANGED")
        self.state["messageId"] = message["messageId"]
        self.save()
        message_id = message["messageId"]
        require(re.fullmatch(r"[A-Za-z0-9_-]{1,64}", message_id), "MESSAGE_ID_INVALID")
        attempts = self.call("/messages/" + message_id + "/attempts", "service",
                             schema="/messages/{messageId}/attempts")
        require(attempts and all(item["channel"] == "LOG" and item["success"] is True for item in attempts),
                "LOG_ATTEMPT_NOT_SUCCESSFUL")
        owned = [row for row in self.inbox() if row["messageId"] == message_id]
        require(len(owned) == 1 and all(owned[0][key] == message[key] for key in ("subject", "body", "status", "channel")),
                "OWN_INBOX_MISSING")
        require(not any(row["messageId"] == message_id for row in self.inbox("other")), "OTHER_INBOX_LEAK")
        denied = self.call("/messages/" + message_id, "other", expected=(403,), schema="/messages/{messageId}")
        require(denied["code"] == "FORBIDDEN_MISSING_PERMISSION", "OWNER_DENIAL_INVALID")
        denied = self.call("/inbox/" + message_id + "/read", "other", "PUT", label="other-read",
                           expected=(404,), schema="/inbox/{messageId}/read")
        require(denied["code"] == "RESOURCE_NOT_FOUND", "OTHER_READ_DENIAL_INVALID")
        require(self.call("/inbox", "service", expected=(403,))["code"] == "FORBIDDEN_MISSING_PERMISSION", "SERVICE_INBOX_ALLOWED")
        receipt = self.call("/inbox/" + message_id + "/read", method="PUT", label="read", schema="/inbox/{messageId}/read")
        again = self.call("/inbox/" + message_id + "/read", method="PUT", label="read", schema="/inbox/{messageId}/read")
        require(receipt == again and receipt["messageId"] == message_id and receipt["readAt"], "READ_RECEIPT_CHANGED")
        require(not any(row["messageId"] == message_id for row in self.inbox(unread=True)), "READ_STILL_UNREAD")
        first = self.change("first", ["LOG"])
        require(self.call("/preferences", method="PUT", body={"channels": ["EMAIL"]}, label="first",
                         expected=(409,))["code"] == "IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY", "PREFERENCE_CONFLICT_INVALID")
        self.change("second", [])
        require(self.call("/preferences", method="PUT", body={"channels": ["LOG"]}, label="first") == first
                and self.order() == [], "OLD_RECEIPT_REWROTE_PREFERENCE")
        require(self.order("other") == self.state["preferences"]["other"], "OTHER_PREFERENCE_CHANGED")
        self.state["verified"] = True
        self.state["phase"] = "restore"
        self.state["readAt"] = receipt["readAt"]
        self.save()
        self.restore()


def main():
    try:
        require(len(sys.argv) == 2 and sys.argv[1] in ("run", "restore"), "PHASE_REQUIRED")
        settings = read_json(private(os.getenv("NOTIFY_ACCEPTANCE_SETTINGS_FILE")))
        require(settings["version"] == 1 and settings["environment"] == "test"
                and settings["testAccountsOnly"] is True and settings["testPreferencesExclusive"] is True, "TEST_ONLY_REQUIRED")
        require(re.fullmatch(r"[0-9a-f]{40}", settings["expectedCommit"]), "FULL_RUNNING_COMMIT_REQUIRED")
        ids = [settings[role]["userId"] for role in ("student", "other")]
        require(all(type(value) is int and value > 0 for value in ids) and len(set(ids)) == 2, "TEST_USER_IDS_REQUIRED")
        for role in ("student", "other"):
            private(settings[role]["headersFile"])
        private(settings["serviceTokenFile"])
        state_file = private(os.getenv("NOTIFY_ACCEPTANCE_STATE_FILE"), write=True)
        require(state_file not in [private(os.getenv("NOTIFY_ACCEPTANCE_SETTINGS_FILE")),
                private(settings["serviceTokenFile"]), *(private(settings[r]["headersFile"]) for r in ("student", "other"))],
                "STATE_INPUT_COLLISION")
        http = Http(settings["urls"])
        digest = hashlib.sha256(json.dumps(settings, sort_keys=True).encode()).hexdigest()
        with locked(state_file):
            if state_file.exists():
                state = read_json(state_file)
                require(state["settingsDigest"] == digest, "SETTINGS_CHANGED")
            else:
                require(sys.argv[1] == "run", "RUN_REQUIRED")
                state = {"run": str(uuid.uuid4()), "settingsDigest": digest, "phase": "run", "operations": {}}
            save = lambda: write_json(state_file, state)
            save()
            runner = Runner(settings, state, save, http)
            runner.authenticate()
            getattr(runner, sys.argv[1])()
            print(json.dumps({"status": "PASSED" if state["phase"] == "complete" else "RESTORED", "phase": state["phase"]}))
        return 0
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except (OSError, KeyError, TypeError, ValueError):
        print("INVALID_SETTINGS_STATE_OR_RESPONSE", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
