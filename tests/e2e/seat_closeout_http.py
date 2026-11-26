#!/usr/bin/env python3
"""REQ-X-008: resumable real HTTP seat delivery acceptance, isolated test only."""
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import sys
import uuid

from seat_closeout_support import CAMPUS, Failure, Http, Pending, locked, plan_times, read_json, require, write_json


def main(arguments=None):
    try:
        args = sys.argv[1:] if arguments is None else arguments
        require(len(args) == 1 and args[0] in ("plan", "prepare", "before", "grace", "expire", "restore"), "PHASE_REQUIRED")
        settings = read_json(os.environ.get("SEAT_E2E_SETTINGS_FILE"))
        require(settings["environment"] == "test" and settings["testConfigExclusive"] is True, "ISOLATED_TEST_REQUIRED")
        require(type(settings["roomId"]) is int and settings["roomId"] > 0, "REAL_ROOM_REQUIRED")
        require(set(settings["urls"]) == {"m1", "identity", "space", "notify"}, "ENDPOINTS_REQUIRED")
        http = Http(settings["urls"])
        signature = hashlib.sha256(json.dumps({key: settings.get(key) for key in (
            "environment", "roomId", "urls", "timeFrom", "auditResourceType", "auditAction")},
            sort_keys=True).encode()).hexdigest()
        state_file = os.environ.get("SEAT_E2E_STATE_FILE")
        with locked(state_file):
            exists = Path(state_file).exists()
            if exists:
                state = read_json(state_file)
                require(state["settingsDigest"] == signature, "STATE_SETTINGS_CHANGED")
            else:
                require(args[0] in ("plan", "prepare"), "PREPARE_REQUIRED")
                state = {"run": str(uuid.uuid4()), "settingsDigest": signature,
                         "plan": plan_times(dt.datetime.now(CAMPUS), settings.get("timeFrom")),
                         "phase": "prepare", "configs": {}, "operations": {}, "evidence": {}}
            if args[0] == "plan":
                write_json(state_file, state)
                print(json.dumps({"status": "PLANNED", **state["plan"]}))
                return 0
            save = lambda: write_json(state_file, state)
            save()
            from seat_closeout_runner import Runner
            runner = Runner(settings, state, save, http)
            getattr(runner, args[0])()
            print(json.dumps({"status": "PASSED" if state["phase"] == "complete" else "STEP_OK",
                              "phase": args[0], "nextPhase": state["phase"], "plan": state["plan"]}))
            return 0
    except Pending as pending:
        print(json.dumps({"status": "PENDING", "nextAt": pending.next_at}))
        return 75
    except Failure as error:
        print(str(error), file=sys.stderr)
        return 1
    except (KeyError, ValueError, TypeError, OSError):
        print("INVALID_SETTINGS_STATE_OR_RESPONSE", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
