"""Bounded transport and evidence checks; never synthesizes business events."""
import datetime as dt
from fractions import Fraction
import http.client
import ipaddress
import json
from pathlib import Path
import sys
import time
from urllib.parse import urlsplit
import uuid
from workflow_http import rfc3339_seconds

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
from identity_secret_files import Failure, locked, read_json, write_json

CAMPUS = dt.timezone(dt.timedelta(hours=8))
PREFIXES = {"identity": "/api/d/identity/v1", "space": "/api/d/space/v1",
            "notify": "/api/d/notify/v1", "m1": "/api/m1/v1"}
SPACE_CONSUMER_PREFIX = "/api/d/space/v2/consumer"


def require(ok, code):
    if not ok:
        raise Failure(code)


def exact(value):
    """Service timestamps remain exact, including submicrosecond precision."""
    if isinstance(value, Fraction):
        return value
    if isinstance(value, dt.datetime):
        require(value.tzinfo is not None, "TIME_ZONE_REQUIRED")
        value = value.isoformat()
    try:
        return rfc3339_seconds(value)
    except (AssertionError, TypeError, ValueError, OverflowError):
        raise Failure("INVALID_RFC3339_TIME") from None


def instant(value):
    """Calendar-only conversion; never silently discards a fractional instant."""
    micros = exact(value) * 1_000_000
    require(micros.denominator == 1, "CALENDAR_PRECISION_REQUIRED")
    result = dt.datetime(1970, 1, 1, tzinfo=dt.timezone.utc) + dt.timedelta(microseconds=int(micros))
    if isinstance(value, dt.datetime):
        zone = value.tzinfo
    elif value[-1:].upper() == "Z":
        zone = dt.timezone.utc
    else:
        offset = value[-6:]
        minutes = int(offset[1:3]) * 60 + int(offset[4:6])
        zone = dt.timezone(dt.timedelta(minutes=minutes * (1 if offset[0] == "+" else -1)))
    return result.astimezone(zone)


class Pending(Exception):
    def __init__(self, next_at=None):
        self.next_at = next_at


def plan_times(now, requested=None):
    now = now.astimezone(CAMPUS)
    start = instant(requested).astimezone(CAMPUS) if requested else now.replace(
        minute=0, second=0, microsecond=0) + dt.timedelta(hours=1)
    if requested is None and start - now < dt.timedelta(minutes=5):
        start += dt.timedelta(hours=1)
    require(start.minute == start.second == start.microsecond == 0
            and start - now >= dt.timedelta(minutes=5), "FUTURE_HOUR_REQUIRED")
    offsets = {"timeFrom": 0, "timeTo": 60, "cancelBefore": -2, "before": -1,
               "grace": 1, "newExpiry": 2, "oldExpiry": 3}
    return {key: (start + dt.timedelta(minutes=minutes)).isoformat() for key, minutes in offsets.items()}


def gate(plan, phase, now):
    lower, upper = {"before": ("before", "timeFrom"), "grace": ("grace", "newExpiry"),
                    "expire": ("newExpiry", "oldExpiry")}[phase]
    if exact(now) < exact(plan[lower]):
        raise Pending(plan[lower])
    require(exact(now) < exact(plan[upper]), "OBSERVATION_WINDOW_MISSED")


def poll(check, seconds=20, monotonic=time.monotonic, sleep=time.sleep):
    require(0 < seconds <= 20, "POLL_BUDGET_INVALID")
    deadline = monotonic() + seconds
    while True:
        result = check()
        if result:
            return result
        remaining = deadline - monotonic()
        if remaining <= 0:
            raise Pending()
        sleep(min(1, remaining))


class Http:
    def __init__(self, urls):
        self.urls = {}
        for service, value in urls.items():
            parsed = urlsplit(value)
            try:
                loopback = parsed.hostname == "localhost" or ipaddress.ip_address(parsed.hostname).is_loopback
            except (ValueError, TypeError):
                loopback = parsed.hostname == "localhost"
            require(service in PREFIXES and parsed.scheme in ("http", "https") and parsed.hostname
                    and not (parsed.username or parsed.password or parsed.query or parsed.fragment)
                    and parsed.path.rstrip("/") in (
                        (PREFIXES["space"], SPACE_CONSUMER_PREFIX) if service == "space"
                        else (PREFIXES[service],))
                    and (parsed.scheme == "https" or loopback), "UNSAFE_ENDPOINT")
            self.urls[service] = parsed

    def call(self, service, path, *, method="GET", body=None, token=None, caller=None,
             key=None, trace=None, expected=(200,)):
        url = self.urls[service]
        headers = {"Content-Type": "application/json", "X-Request-Id": trace or str(uuid.uuid4())}
        if token:
            headers["Authorization"] = "Bearer " + token
        if caller:
            headers["X-Caller-Service"] = caller
        if key:
            headers["Idempotency-Key"] = key
        data = None if body is None else json.dumps(body).encode()
        retryable = method == "GET" or bool(key)
        for attempt in range(3):
            connection = None
            try:
                kind = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
                connection = kind(url.hostname, url.port, timeout=1)
                connection.connect()
                connection.sock.settimeout(3)
                connection.request(method, url.path.rstrip("/") + path, data, headers)
                response = connection.getresponse()
                raw = response.read(1_048_577)
                require(len(raw) <= 1_048_576, "RESPONSE_TOO_LARGE")
                if response.status >= 500 and retryable and attempt < 2:
                    time.sleep(.1)
                    continue
                require(response.status in expected, "HTTP_" + service + "_" + str(response.status))
                try:
                    return json.loads(raw) if raw else None
                except ValueError:
                    raise Failure("INVALID_RESPONSE") from None
            except (OSError, http.client.HTTPException):
                if not retryable or attempt == 2:
                    raise Failure("CONNECTION_FAILED") from None
                time.sleep(.1)
            finally:
                if connection:
                    connection.close()


def delivery(row, inbox, user, room, seat, scheduled=None):
    require(row["status"] == "SENT" and row.get("sentAt"), "REMOTE_DELIVERY_NOT_SENT")
    exact(row["sentAt"])
    require(row["recipients"] == [{"userId": user}], "WRONG_RECIPIENT")
    require(row.get("subject") and row.get("body") and room in row["subject"] + row["body"]
            and seat in row["body"] and "${" not in row["subject"] + row["body"], "UNRENDERED_MESSAGE")
    if scheduled:
        require(row.get("scheduledAt") and exact(row["scheduledAt"]) == exact(scheduled), "SCHEDULE_CHANGED")
        require(exact(row["sentAt"]) >= exact(scheduled), "EARLY_DELIVERY")
    matches = [item for item in inbox if item["messageId"] == row["messageId"]]
    require(len(matches) == 1 and all(matches[0].get(key) == row[key]
            for key in ("status", "subject", "body")), "INBOX_DELIVERY_MISSING")
    return {key: row.get(key) for key in ("messageId", "bizKey", "status", "sentAt", "scheduledAt")}


def cancelled(row, inbox, message_id):
    require(row["messageId"] == message_id and row["status"] == "CANCELLED"
            and not row.get("sentAt") and row["attemptCount"] == 0
            and not any(item["messageId"] == message_id for item in inbox), "CANCELLED_MESSAGE_DELIVERED")


def audit_proof(rows, reservation, resource_type, action):
    matches = [row for row in rows if row["service"] == "m1-seat"
               and row["resourceType"] == resource_type and row["resourceId"] == str(reservation)
               and row["action"] == action]
    require(len(matches) == 1, "VIOLATION_AUDIT_MISSING_OR_DUPLICATE")
    event = matches[0]
    require(set(event) == {"eventId", "service", "actorId", "actorType", "action", "resourceType",
            "resourceId", "before", "after", "occurredAt", "requestId"}, "AUDIT_FIELDS_INVALID")
    require(resource_type == "SEAT_RESERVATION" and action == "SEAT_RESERVATION_VIOLATED"
            and event["eventId"] == f"m1-seat:reservation:{reservation}:violated"
            and event["actorType"] == "SYSTEM" and event["actorId"] is None
            and event.get("before", {}).get("status") == "RESERVED"
            and event.get("after", {}).get("status") == "VIOLATED"
            and event["after"].get("source") == "M1_SELF"
            and event["after"].get("reason") == "CHECKIN_TIMEOUT", "VIOLATION_AUDIT_INVALID")
    require(_uuid(event["requestId"]), "AUDIT_TRACE_INVALID")
    exact(event["occurredAt"])
    allowed = {"status", "reason", "source", "roomId", "seatId", "reservationId"}
    require(all(set(event.get(key, {})) <= allowed for key in ("before", "after")), "AUDIT_PERSONAL_DATA")
    return event


def _uuid(value):
    try:
        uuid.UUID(value)
        return True
    except (ValueError, TypeError, AttributeError):
        return False


def operation(journal, save, label):
    if label not in journal["operations"]:
        journal["operations"][label] = {"key": str(uuid.uuid4()), "trace": str(uuid.uuid4())}
        save()
    return journal["operations"][label]


def same_config(first, second):
    return first["value"] == second["value"] and first["version"] == second["version"]


def change_config(api, journal, save, config_key, value, label):
    configs = journal["configs"]
    if config_key not in configs:
        current = api("identity", "/configs/" + config_key, role="admin")
        configs[config_key] = {"original": current, "last": current}
        save()
    record = configs[config_key]
    op = operation(journal, save, label)
    if "response" in op:
        return op["response"]
    current = api("identity", "/configs/" + config_key, role="admin")
    if "previous" not in op:
        require(same_config(current, record["last"]), "CONFIG_CHANGED_EXTERNALLY")
        op.update(previous=current, configKey=config_key, value=value)
        save()
    previous = op["previous"]
    require(same_config(current, previous) or (current["value"] == value
            and current["version"] == previous["version"] + 1), "CONFIG_CHANGED_EXTERNALLY")
    result = api("identity", "/configs/" + config_key, role="admin", method="PUT",
                 body={"value": value}, key=op["key"], trace=op["trace"])
    require(result["value"] == value and result["version"] == previous["version"] + 1, "CONFIG_RECEIPT_CHANGED")
    latest = api("identity", "/configs/" + config_key, role="admin")
    require(same_config(latest, result), "CONFIG_CHANGED_EXTERNALLY")
    record["last"], op["response"] = result, result
    save()
    return result


def restore_configs(api, journal, save):
    for label, op in list(journal["operations"].items()):
        if "configKey" in op and "response" not in op:
            change_config(api, journal, save, op["configKey"], op["value"], label)
    for key, record in journal["configs"].items():
        current = api("identity", "/configs/" + key, role="admin")
        require(same_config(current, record["last"]), "CONFIG_CHANGED_EXTERNALLY")
    for key, record in journal["configs"].items():
        change_config(api, journal, save, key, record["original"]["value"], "restore:" + key)
