"""Independent read-only review; original failed results are never rewritten."""
import datetime as dt
from fractions import Fraction
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import urlencode
import uuid

from seat_closeout_support import (CAMPUS, Failure, Http, Pending, _uuid, audit_proof,
    cancelled, delivery, exact, instant, read_json, require, write_json)
from identity_secret_files import path_checked


def statistics_days(requested_end):
    end = instant(requested_end).astimezone(CAMPUS)
    require(end.minute == end.second == end.microsecond == 0, "REQUESTED_HOUR_REQUIRED")
    return str(end.date()), str(end.date() + dt.timedelta(days=1))


def same_booking(original, current):
    require(all(current[key] == original[key] for key in ("reservationId", "roomId", "seatId")),
            "BOOKING_ID_CHANGED")
    require(all(exact(current[key]) == exact(original[key]) for key in ("timeFrom", "timeTo")),
            "BOOKING_INTERVAL_CHANGED")


def completion_proof(device, current, events, before, statistics, now):
    original = device["bookings"]["initial"]
    end = exact(original["timeTo"])
    if exact(now) < end:
        raise Pending(original["timeTo"])
    same_booking(original, current)
    if current["status"] == "CHECKED_IN":
        raise Pending()
    require(current["status"] == "COMPLETED", "NORMAL_COMPLETION_NOT_PROVEN")
    checkin = device["evidence"]["checkin"]
    require(checkin["status"] == "CHECKED_IN" and checkin["reservationId"] == original["reservationId"],
            "ORIGINAL_CHECKIN_REQUIRED")
    require(exact(current["checkedInAt"]) == exact(checkin["checkedInAt"]), "CHECKED_IN_AT_CHANGED")
    require(exact(original["timeFrom"]) <= exact(current["checkedInAt"]) <
            min(end, exact(original["checkinDeadline"])), "CHECKIN_OUTSIDE_WINDOW")
    matches = [event for event in events if event["action"] == "SEAT_RESERVATION_COMPLETED"]
    if not matches:
        raise Pending()
    require(len(matches) == 1, "AUDIT_NOT_UNIQUE")
    event = matches[0]
    require(set(event) == {"eventId", "service", "actorType", "actorId", "action", "resourceType",
            "resourceId", "before", "after", "occurredAt", "requestId"}, "AUDIT_FIELDS_INVALID")
    require(event["eventId"] == f"m1-seat:reservation:{original['reservationId']}:completed"
            and event["service"] == "m1-seat" and event["resourceType"] == "SEAT_RESERVATION"
            and event["resourceId"] == str(original["reservationId"])
            and event["actorType"] == "SYSTEM" and event["actorId"] is None
            and event["before"] == {"status": "CHECKED_IN"}
            and event["after"] == {"status": "COMPLETED", "source": "M1_SELF"}
            and _uuid(event["requestId"]), "COMPLETION_AUDIT_INVALID")
    require(exact(event["occurredAt"]) >= end, "COMPLETION_BEFORE_END")
    room = original["roomId"]
    previous = [row for row in before["rooms"] if row["roomId"] == room]
    present = [row for row in statistics["rooms"] if row["roomId"] == room]
    require(len(previous) == len(present) == 1, "STATISTICS_ROOM_REQUIRED")
    old, new = previous[0], present[0]
    delta = new["completedReservations"] - old["completedReservations"]
    require(delta >= 1, "COMPLETION_NOT_COUNTED")
    require(new["activeSeatCount"] == old["activeSeatCount"] == 4, "SEAT_COUNT_CHANGED")
    require(abs(Fraction(str(new["turnoverRate"])) - Fraction(new["completedReservations"], 4))
            < Fraction(1, 10**9), "TURNOVER_INVALID")
    return {"reservation": current, "audit": event, "statistics": statistics, "completedDelta": delta}


def expiry_proof(state, current, violations, free_seats, events):
    require(state["phase"] == "aborted" and state["restored"] is True, "ORIGINAL_FAILED_RESTORED_REQUIRED")
    original = state["liveReservation"]
    same_booking(original, current)
    require(current["status"] == "VIOLATED", "RESERVATION_NOT_VIOLATED")
    rows = [row for row in violations if row["reservationId"] == original["reservationId"]]
    require(len(rows) == 1 and rows[0]["userId"] == state["identities"]["student"]
            and rows[0]["reason"] == "CHECKIN_TIMEOUT" and rows[0]["roomId"] == original["roomId"]
            and rows[0]["seatId"] == original["seatId"], "VIOLATION_NOT_UNIQUE")
    require(any(row["seatId"] == original["seatId"] for row in free_seats), "SEAT_NOT_RELEASED")
    event = audit_proof(events, original["reservationId"], "SEAT_RESERVATION", "SEAT_RESERVATION_VIOLATED")
    proof = state["evidence"]["violated"]
    require(proof["status"] == "SENT" and proof["messageId"], "ORIGINAL_SENT_PROOF_REQUIRED")
    for value in (event["occurredAt"], proof["sentAt"], rows[0]["occurredAt"]):
        require(exact(state["plan"]["newExpiry"]) <= exact(value) < exact(state["plan"]["oldExpiry"]),
                "OUTSIDE_ORIGINAL_WINDOW")
    require(exact(proof["sentAt"]) >= exact(event["occurredAt"]), "NOTIFY_BEFORE_VIOLATION")
    return {"originalPhase": state["phase"], "reservation": current, "violation": rows[0],
            "audit": event, "originalNotification": proof, "seatReleasedAtReview": True}


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def page(api, service, path, role):
    rows, number = [], 0
    while number < 100:
        result = api(service, path + ("&" if "?" in path else "?") +
                     urlencode({"page": number, "size": 100}), role=role)
        rows.extend(result["items"])
        if len(rows) >= result["total"]:
            require(len(rows) == result["total"], "PAGE_TOTAL_CHANGED")
            return rows
        require(result["items"], "PAGE_INVALID")
        number += 1
    raise Failure("PAGE_LIMIT_EXCEEDED")


def execute(mode):
    require(mode in ("expiry", "completion"), "READONLY_MODE_REQUIRED")
    sha, tool_sha = os.environ.get("M1_RECHECK_RUNTIME_SHA", ""), os.environ.get("M1_RECHECK_TOOL_SHA", "")
    require(all(re.fullmatch(r"[0-9a-f]{40}", value) for value in (sha, tool_sha)), "FIXED_SHAS_REQUIRED")
    source = Path(os.environ["M1_RECHECK_RUNTIME_ROOT"])
    require(subprocess.check_output(["git", "-C", str(source), "rev-parse", "HEAD"], text=True).strip() == sha,
            "RUNTIME_SOURCE_MISMATCH")
    from cloud_identity_apply import running
    running(dict(os.environ), sha)
    manifest = read_json(os.environ["M1_RECHECK_MANIFEST"])
    require(manifest["toolSHA"] == tool_sha, "TOOL_SHA_MISMATCH")
    tool_root = Path(__file__).resolve().parents[2]
    require(all(digest(tool_root / name) == expected for name, expected in manifest["files"].items())
            and "tests/e2e/seat_closeout_recheck.py" in manifest["files"], "TOOL_SNAPSHOT_MISMATCH")
    private = Path(os.environ["M1_RECHECK_ORIGINAL"])
    names = ("seat.settings", "seat.state", "device.settings", "device.state", "statistics-before.json",
             "restore-proof.json", "expire-audit-diagnosis.json", "completion_observer.py",
             "completion_background.py", "natural_runner.py")
    inputs = {name: path_checked(private / name) for name in names}
    hashes = {name: digest(path) for name, path in inputs.items()}
    seat, device = read_json(inputs["seat.state"]), read_json(inputs["device.state"])
    seat_settings, device_settings = read_json(inputs["seat.settings"]), read_json(inputs["device.settings"])
    baseline, diagnosis = read_json(inputs["statistics-before.json"]), read_json(inputs["expire-audit-diagnosis.json"])
    require(baseline["candidate"] == diagnosis["candidate"] == sha, "ORIGINAL_CANDIDATE_MISMATCH")
    restore = read_json(inputs["restore-proof.json"])
    require(restore["restored"] is True and all(row["matchesOriginal"] and row["matchesReceipt"]
            for row in restore["configs"].values()), "RESTORE_PROOF_REQUIRED")
    now = dt.datetime.now(CAMPUS)
    if mode == "completion" and exact(now) < exact(device["bookings"]["initial"]["timeTo"]):
        raise Pending(device["bookings"]["initial"]["timeTo"])
    settings = seat_settings if mode == "expiry" else device_settings
    http, tokens = Http(settings["urls"]), {}
    for role, credentials in (("admin", seat_settings["admin"]), ("student", settings["student"])):
        tokens[role] = http.call("identity", "/auth/login", method="POST",
            body={**credentials, "channel": "WEB"}, key=str(uuid.uuid4()))["accessToken"]
    def api(service, path, role="student"):
        return http.call(service, path, token=tokens[role], caller="m1-seat" if role == "service" else None)
    for role, expected_id in (("admin", seat["identities"]["admin"]),
                             ("student", (seat if mode == "expiry" else device)["identities"]["student"])):
        require(api("identity", "/me", role)["id"] == expected_id, "ORIGINAL_IDENTITY_CHANGED")
    for permission in ("AUDIT_READ", "STATISTICS_READ") if mode == "completion" else ("AUDIT_READ",):
        verdict = http.call("identity", "/authorize", method="POST", token=tokens["admin"],
            body={"subjectId": seat["identities"]["admin"], "permission": permission})
        require(verdict["allowed"] is True, "CURRENT_PERMISSION_REQUIRED")
    booking = seat["liveReservation"] if mode == "expiry" else device["bookings"]["initial"]
    rid = booking["reservationId"]
    current = api("m1", "/reservations/" + str(rid))
    audit_path = "/audit-events?" + urlencode({"service": "m1-seat", "resourceType": "SEAT_RESERVATION",
                                               "resourceId": str(rid)})
    events = page(api, "identity", audit_path, "admin")
    if mode == "completion":
        start, end = statistics_days(booking["timeTo"])
        stats = api("m1", "/statistics/rooms?" + urlencode({"roomId": booking["roomId"],
                    "from": start, "to": end}), "admin")
        proof = completion_proof(device, current, events, baseline["statistics"], stats, now)
    else:
        violations = page(api, "m1", "/violations", "student")
        seats = api("m1", f"/rooms/{booking['roomId']}/available-seats?" +
                    urlencode({"from": seat["plan"]["timeFrom"], "to": seat["plan"]["timeTo"]}))
        proof = expiry_proof(seat, current, violations, seats, events)
        saved = audit_proof(diagnosis["auditPage"]["items"], rid, "SEAT_RESERVATION", "SEAT_RESERVATION_VIOLATED")
        require(saved == proof["audit"], "SAVED_AUDIT_CHANGED")
        token = read_json(seat_settings["m1TokenFile"])
        require(token["environment"] == "test" and token["service"] == "m1-seat", "SERVICE_BINDING_MISMATCH")
        tokens["service"] = token["accessToken"]
        require(api("identity", "/me", "service")["id"] == seat["identities"]["service"], "SERVICE_ID_CHANGED")
        def message(kind):
            suffix = "violated" if kind == "violated" else "remind-" + kind
            rows = page(api, "notify", "/messages?" + urlencode({"bizKey": f"m1:reservation:{rid}:{suffix}"}), "service")
            require(len(rows) == 1, "MESSAGE_NOT_UNIQUE")
            return api("notify", "/messages/" + rows[0]["messageId"], "service")
        inbox = page(api, "notify", "/inbox", "student")
        for kind, planned in (("before", seat["plan"]["before"]), ("grace", seat["plan"]["grace"]),
                              ("violated", None)):
            row = message(kind)
            observed = delivery(row, inbox, seat["identities"]["student"], booking["roomName"],
                                booking["seatNo"], planned)
            require(observed == seat["evidence"][kind], "ORIGINAL_NOTIFICATION_CHANGED")
        cancelled_row = api("notify", "/messages/" + seat["cancelMessageId"], "service")
        cancelled(cancelled_row, inbox, seat["cancelMessageId"])
    require(all(digest(path) == hashes[name] for name, path in inputs.items()), "ORIGINAL_INPUT_CHANGED")
    running(dict(os.environ), sha)
    report = {"status": "RETROSPECTIVE_EXPIRY_VERIFIED" if mode == "expiry" else "COMPLETION_OBSERVED",
              "runtimeSHA": sha, "toolSHA": tool_sha, "at": now.isoformat(), "inputHashes": hashes,
              "originalNaturalResult": "FAILED_RESTORED", "restoreVerified": True, "proof": proof}
    output = path_checked(os.environ["M1_RECHECK_REPORT"], write=True)
    require(private.resolve() not in output.parents, "ORIGINAL_REPORT_OVERWRITE_FORBIDDEN")
    write_json(output, report)
    print(json.dumps({"status": report["status"], "runtimeSHA": sha, "toolSHA": tool_sha,
                      "reservationId": rid, "report": str(output), "restoreVerified": True}))


if __name__ == "__main__":
    try:
        execute(sys.argv[1])
    except Pending as pending:
        print(json.dumps({"status": "PENDING", "nextAt": pending.next_at}))
        raise SystemExit(75)
    except Failure as failure:
        print(json.dumps({"status": "RECHECK_FAILED", "code": str(failure)}))
        raise SystemExit(1)
    except Exception as failure:
        print(json.dumps({"status": "RECHECK_FAILED", "code": "INVALID_RECHECK_INPUT",
                          "type": type(failure).__name__}))
        raise SystemExit(1)
