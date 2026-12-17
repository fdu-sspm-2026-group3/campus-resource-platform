"""只在 CodeArts 路径使用经评审锁定的历史发布证据。"""
from pathlib import Path
import time

from identity_secret_files import Failure, path_checked
from release_artifact import trusted
from release_manifest import ReleaseError, validate, version_checked

STATE = Path("/home/csp-runner/private/codearts-release/runs")
# 版本 → 原标签提交、CI 运行、原 CodeArts 运行、交接摘要、镜像清单摘要。
PINS = {
    "v0.4.23": (
        "a8d2082d0a5cc0536e6616be561d8b81ad4a3a6d", 48316890400,
        "d728a31880bb4dbaababcb14f278ac24",
        "sha256:a8da46eb7b6f730b3e55742c1125899eff6c786b997b34eb4e273c1585e844b4",
        "sha256:da5cd8fa86755bbab4dc51a76ab0a07c580967d5a1824a988f3a5df58495ae85",
    ),
    "v0.4.24": (
        "5a2f5d9a0c5ccba7c7e42a2265dc506ff7d9ae0b", 48316890469,
        "30429e7eb85e42f692c97ba0da136dc4",
        "sha256:6f4819a1260ca1eeb39dd4628d124178ceaf1bec23386b28a60b5f14fa1a773a",
        "sha256:d0c30658ee7dd2018699a999afdb43c583d6cee60e199591be68b9a9bf38b9cb",
    ),
}
CONTEXT = "CODEARTS_APPROVED_RUN_ID"


def receipt(run):
    from codearts_pipeline import RUN, load

    if not isinstance(run, str) or not RUN.fullmatch(run):
        raise ReleaseError("INVALID_CODEARTS_PIPELINE_COMMAND")
    path = path_checked(STATE / (run + ".json"))
    if path.stat().st_size > 2 * 1024 * 1024:
        raise ReleaseError("CODEARTS_RUN_RECORD_TOO_LARGE")
    record = load(STATE, run)
    if type(record.get("schemaVersion")) is not int or record["schemaVersion"] != 1:
        raise ReleaseError("CODEARTS_RUN_RECORD_INVALID")
    return record


def resolve(root, version, run_id=None, request=None):
    from codearts_pipeline import digest
    from release_handoff import migrations

    pin = PINS.get(version_checked(version))
    if pin is None:
        return trusted(root, version, run_id, request)
    commit, ci, run, handoff_hash, manifest_hash = pin
    if run_id is not None and (type(run_id) is not int or run_id != ci):
        raise ReleaseError("HISTORICAL_RELEASE_RUN_MISMATCH")
    try:
        record = receipt(run)
        if (record["status"] != "VERIFIED" or record["intent"] != ["release", version, ci]
                or record["handoffDigest"] != handoff_hash):
            raise ValueError()
        release = record["handoff"]["release"]
        manifest = validate(root, release["manifest"], version, ci)
        if (manifest["commit"] != commit or manifest_hash != digest(manifest)
                or release["manifestSha256"] != manifest_hash
                or release["migrations"] != migrations(root, commit)):
            raise ValueError()
        return manifest
    except (Failure, ReleaseError, OSError, KeyError, ValueError, TypeError):
        raise ReleaseError("HISTORICAL_RELEASE_RECEIPT_INVALID") from None


def approved(root, version, run_id, request, *, reviewed, operation, pipeline_run):
    """下游启动再次核对本次执行中的回执。实际审核由 CodeArts 任务约束。"""
    from codearts_pipeline import digest

    try:
        record = receipt(pipeline_run)
        release = record["handoff"]["release"]
        action = {"up": "release", "rollback": "rollback"}[operation]
        if (version not in PINS or record["status"] != "APPLYING"
                or time.time() - record["createdAt"] > 90000
                or record["intent"] != [action, version, run_id]
                or not reviewed or reviewed != release["manifestSha256"]
                or reviewed != digest(release["manifest"])):
            raise ValueError()
    except (Failure, ReleaseError, OSError, KeyError, ValueError, TypeError):
        raise ReleaseError("CODEARTS_APPROVED_RELEASE_MISMATCH") from None
    manifest = resolve(root, version, run_id, request)
    if manifest != release["manifest"]:
        raise ReleaseError("CODEARTS_APPROVED_RELEASE_MISMATCH")
    return manifest


def evidence(version):
    pin = PINS.get(version)
    if pin:
        return {"source": "codearts-verified-history", "originalRun": pin[2]}
    return {"source": "github-ci"}
