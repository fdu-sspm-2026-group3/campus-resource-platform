"""REQ-M1-005 real HTTP acceptance; credentials/config application stays external."""
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import sys
import uuid

from seat_closeout_support import CAMPUS, Failure, Http, Pending, instant, locked, read_json, require, write_json

PHASES = ("plan", "prepare", "checkin", "rotate", "rollover", "revoke", "cleanup")


def digest(settings):
    fields = ("environment", "roomId", "wrongRoomId", "urls", "timeFrom", "rolloverTimeFrom", "deviceTokenFile")
    return hashlib.sha256(json.dumps({key: settings.get(key) for key in fields}, sort_keys=True).encode()).hexdigest()


def new_state(settings, now):
    start = instant(settings["timeFrom"]) if settings.get("timeFrom") else (
        now.replace(minute=0, second=0, microsecond=0) + dt.timedelta(hours=1))
    if not settings.get("timeFrom") and start - now < dt.timedelta(minutes=5):
        start += dt.timedelta(hours=1)
    require(start.minute == start.second == start.microsecond == 0
            and start - now >= dt.timedelta(minutes=5), "FUTURE_HOUR_REQUIRED")
    midnight = dt.datetime.combine(start.astimezone(CAMPUS).date() + dt.timedelta(days=1), dt.time(), CAMPUS)
    rollover = instant(settings["rolloverTimeFrom"]) if settings.get("rolloverTimeFrom") else midnight
    require(rollover.minute == rollover.second == rollover.microsecond == 0
            and rollover >= midnight, "REAL_NEXT_DAY_HOUR_REQUIRED")
    return {"run": str(uuid.uuid4()), "settingsDigest": digest(settings), "operations": {}, "bookings": {},
            "evidence": {}, "plan": {"timeFrom": start.isoformat(),
                "timeTo": (start + dt.timedelta(hours=1)).isoformat(),
                "rolloverTimeFrom": rollover.isoformat(),
                "rolloverTimeTo": (rollover + dt.timedelta(hours=1)).isoformat()}}


def complete(state):
    return all(name in state["evidence"] for name in ("checkin", "rotate", "rollover", "revoke"))


def main(arguments=None):
    try:
        args = sys.argv[1:] if arguments is None else arguments
        require(len(args) == 1 and args[0] in PHASES, "PHASE_REQUIRED")
        settings = read_json(os.environ.get("CHECKIN_HTTP_SETTINGS_FILE"))
        require(settings["environment"] == "test" and settings["testDeviceExclusive"] is True, "ISOLATED_TEST_REQUIRED")
        require(set(settings["urls"]) == {"identity", "m1"}, "ENDPOINTS_REQUIRED")
        Http(settings["urls"])
        require(all(type(settings[key]) is int and settings[key] > 0 for key in ("roomId", "wrongRoomId"))
                and settings["roomId"] != settings["wrongRoomId"], "DISTINCT_REAL_ROOMS_REQUIRED")
        target = os.environ.get("CHECKIN_HTTP_STATE_FILE")
        require(target, "STATE_FILE_REQUIRED")
        with locked(target):
            if Path(target).exists():
                state = read_json(target)
                require(state["settingsDigest"] == digest(settings), "STATE_SETTINGS_CHANGED")
            else:
                require(args[0] in ("plan", "prepare"), "PREPARE_REQUIRED")
                state = new_state(settings, dt.datetime.now(CAMPUS))
            save = lambda: write_json(target, state)
            save()
            if args[0] == "plan":
                print(json.dumps({"status": "PLANNED", **state["plan"]}))
                return 0
            from checkin_device_runner import Runner
            getattr(Runner(settings, state, save), args[0])()
            print(json.dumps({"status": "PASSED" if complete(state) else "STEP_OK",
                              "phase": args[0], "completed": sorted(state["evidence"]), "plan": state["plan"]}))
            return 0
    except Pending as pending:
        print(json.dumps({"status": "PENDING", "nextAt": pending.next_at}))
        return 75
    except Failure as error:
        print(str(error), file=sys.stderr)
        return 1
    except (KeyError, ValueError, TypeError, OSError, AttributeError):
        print("INVALID_SETTINGS_STATE_OR_RESPONSE", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
