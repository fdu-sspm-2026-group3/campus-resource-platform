#!/usr/bin/env python3
"""将原生审核前后的发布对象固定到仓库外私有运行记录。"""
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import time
from identity_secret_files import Failure, locked, read_json, write_json
from release_artifact import trusted
from release_handoff import build, verified
from release_manifest import ReleaseError

ROOT = Path(__file__).resolve().parents[1]
STATE = Path("/home/csp-runner/private/codearts-release/runs")
RUN = re.compile(r"[A-Za-z0-9_-]{1,128}\Z")
VERSION = re.compile(r"v(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\Z")


def parse(args):
    if len(args) == 2 and args[0] in ("apply", "verify") and RUN.fullmatch(args[1]):
        return tuple(args)
    if (len(args) == 5 and args[0] == "preflight" and RUN.fullmatch(args[1])
            and args[2] in ("release", "rollback") and VERSION.fullmatch(args[3])
            and re.fullmatch(r"[1-9][0-9]{0,19}", args[4])):
        return (*args[:4], int(args[4]))
    raise ReleaseError("INVALID_CODEARTS_PIPELINE_COMMAND")


def digest(value):
    return "sha256:" + hashlib.sha256(json.dumps(
        value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def load(state, run):
    if not isinstance(run, str) or not RUN.fullmatch(run):
        raise ReleaseError("INVALID_CODEARTS_PIPELINE_COMMAND")
    try:
        data = read_json(Path(state) / (run + ".json"))
        if data.get("runId") != run or data.get("handoffDigest") != digest(data["handoff"]):
            raise ReleaseError("CODEARTS_RUN_RECORD_INVALID")
        return data
    except (Failure, KeyError, ValueError, TypeError):
        raise ReleaseError("CODEARTS_RUN_RECORD_REQUIRED") from None


def save(state, run, record):
    try:
        write_json(Path(state) / (run + ".json"), record)
    except Failure:
        raise ReleaseError("UNSAFE_CODEARTS_RUN_RECORD") from None


def runtime_record(manifest, volume, database_ids):
    return {"version": manifest["version"], "commit": manifest["commit"],
            "runId": manifest["runId"], "images": copy.deepcopy(manifest["images"]),
            "volume": volume, "databaseIds": database_ids}


def matches(actual, manifest):
    return isinstance(actual, dict) and all(
        actual.get(key) == manifest[key] for key in ("version", "commit", "runId", "images"))


def preserved(before, after):
    if before is None:
        return
    if not isinstance(after, dict) or before["volume"] != after.get("volume"):
        raise ReleaseError("CODEARTS_PRODUCTION_VOLUME_CHANGED")
    for database, tables in before["databaseIds"].items():
        for table, ids in tables.items():
            remaining = after.get("databaseIds", {}).get(database, {}).get(table, [])
            if not set(ids).issubset(remaining):
                raise ReleaseError("CODEARTS_PRODUCTION_ROWS_LOST")


def preflight(run, operation, version, ci, root=ROOT, state=STATE,
              request=None, runtime=None, resolver=trusted):
    parse(["preflight", run, operation, version, str(ci)])
    state = Path(state)
    try:
        with locked(state / "state"):
            current = runtime()
            path = state / (run + ".json")
            if path.exists() or path.is_symlink():
                existing = load(state, run)
                if existing["intent"] != [operation, version, ci]:
                    raise ReleaseError("CODEARTS_RUN_INTENT_MISMATCH")
                if existing["status"] != "PREFLIGHT" or existing["before"] != current:
                    raise ReleaseError("CODEARTS_RUN_STATE_CHANGED")
                candidate = verified(root, version, ci, request, resolver)
                if candidate != existing["handoff"]["release"]:
                    raise ReleaseError("CODEARTS_REVIEWED_RELEASE_CHANGED")
                return existing
            if operation == "rollback" and current is None:
                raise ReleaseError("CODEARTS_RUNNING_RELEASE_REQUIRED")
            previous_version = current["version"] if current is not None else None
            previous_ci = current["runId"] if current is not None else None
            # 所有升级也提前筛选可回退性；只接受同一组迁移的应用版本。
            handoff = build(root, version, ci, previous_version, previous_ci, request, resolver)
            if current is not None and not matches(current, handoff["rollback"]["manifest"]):
                raise ReleaseError("CODEARTS_RUNNING_RELEASE_MISMATCH")
            record = {"schemaVersion": 1, "runId": run, "intent": [operation, version, ci],
                      "createdAt": int(time.time()), "status": "PREFLIGHT",
                      "before": current, "handoff": handoff, "handoffDigest": digest(handoff)}
            save(state, run, record)
            return record
    except Failure:
        raise ReleaseError("UNSAFE_CODEARTS_RUN_RECORD") from None


def apply(run, root=ROOT, state=STATE, request=None, runtime=None, deploy=None, resolver=trusted):
    try:
        with locked(Path(state) / "state"):
            record = load(state, run)
            manifest = record["handoff"]["release"]["manifest"]
            current = runtime()
            if record["status"] in ("APPLIED", "VERIFIED", "APPLYING"):
                if not matches(current, manifest):
                    raise ReleaseError("CODEARTS_RELEASE_RESULT_UNCONFIRMED")
                preserved(record["before"], current)
                # 已完成的历史回执保持 VERIFIED；重试不会降低其状态。
                if record["status"] == "APPLYING":
                    record["status"] = "APPLIED"
                    save(state, run, record)
                return record
            if record["status"] != "PREFLIGHT" or time.time() - record["createdAt"] > 90000:
                raise ReleaseError("CODEARTS_RUN_EXPIRED_OR_INVALID")
            if current != record["before"]:
                raise ReleaseError("CODEARTS_RUN_STATE_CHANGED")
            if request is None:
                from release_manifest import refresh
                refresh(root, manifest["version"])
            release = verified(root, manifest["version"], manifest["runId"], request, resolver)
            if release != record["handoff"]["release"]:
                raise ReleaseError("CODEARTS_REVIEWED_RELEASE_CHANGED")
            record["status"] = "APPLYING"
            save(state, run, record)
            # 调用必须来自原生审核通过后的固定任务；此记录不产生审批证明。
            deploy(record["intent"][0] + " " + manifest["version"] + " "
                   + str(manifest["runId"]) + " " + release["manifestSha256"])
            current = runtime()
            if not matches(current, manifest):
                raise ReleaseError("CODEARTS_RELEASE_RESULT_UNCONFIRMED")
            preserved(record["before"], current)
            record["status"] = "APPLIED"
            save(state, run, record)
            return record
    except Failure:
        raise ReleaseError("UNSAFE_CODEARTS_RUN_RECORD") from None


def verify(run, state=STATE, runtime=None):
    try:
        with locked(Path(state) / "state"):
            record = load(state, run)
            if record["status"] not in ("APPLIED", "VERIFIED"):
                raise ReleaseError("CODEARTS_RELEASE_NOT_APPLIED")
            current = runtime()
            if not matches(current, record["handoff"]["release"]["manifest"]):
                raise ReleaseError("CODEARTS_RELEASE_RESULT_UNCONFIRMED")
            preserved(record["before"], current)
            record["status"] = "VERIFIED"
            save(state, run, record)
            return record
    except Failure:
        raise ReleaseError("UNSAFE_CODEARTS_RUN_RECORD") from None


def main():
    try:
        args = parse(sys.argv[1:])
        from codearts_runtime import session, observe, deployed
        from release_history import evidence, resolve
        with session(args[3] if args[0] == "preflight" else None) as (root, _):
            runtime = lambda: observe(root)
            if args[0] == "preflight":
                record = preflight(*args[1:], root=root, runtime=runtime, resolver=resolve)
                previous = record["handoff"]["rollback"]
                print(json.dumps({"runId": record["runId"], "operation": record["intent"][0],
                                  "release": record["handoff"]["release"],
                                  "previous": previous,
                                  "evidence": evidence(args[3]),
                                  "previousEvidence": evidence(previous["manifest"]["version"]) if previous else None,
                                  "handoffDigest": record["handoffDigest"]}, ensure_ascii=False))
            elif args[0] == "apply":
                record = apply(args[1], root=root, runtime=runtime, resolver=resolve,
                               deploy=lambda command: deployed(command, root, args[1]))
            else:
                record = verify(args[1], runtime=runtime)
        print("CODEARTS_PIPELINE_" + record["status"] + " run=" + args[1])
        return 0
    except ReleaseError as error:
        print(str(error), file=sys.stderr)
        return 1
    except Exception:
        print("CODEARTS_PIPELINE_FAILED", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
