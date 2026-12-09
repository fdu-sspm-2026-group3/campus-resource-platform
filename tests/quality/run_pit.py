"""固定核心抽样，在仓库外保存每轮证据，由 Make 调用。"""
import argparse
import json
import os
from pathlib import Path
import shlex
import signal
import subprocess
import tempfile
import time
from pit_report import summarize

PREFIX = "com.fudan.csp."
STAGES = {
    "m3": ("m3-ticket", ["m3ticket.domain.ticket.TicketStateMachine"],
           ["m3ticket.domain.ticket.TicketStateMachineTest"]),
    "identity": ("d-identity", ["didentity.application.RbacAuthorizationService", "didentity.application.AuditAccess"],
                 ["didentity.application.RbacAuthorizationTest", "didentity.IdentityAuthorizeHttpTest",
                  "didentity.CrossSubjectAuthorizeHttpTest", "didentity.IdentityAuditHttpTest",
                  "didentity.ConfigCurrentAuthorizationHttpTest"]),
    "m1": ("m1-seat", ["m1seat.domain.BookingTimePolicy", "m1seat.application.RoomClaimService"],
           ["m1seat.ReservationCreationHttpTest", "m1seat.RoomClaimHttpTest"]),
    "m2": ("m2-room", ["m2room.application.ApprovalRuleSelector", "m2room.application.BookingApprovalWriter",
                      "m2room.application.WorkflowNodes"],
           ["m2room.api.ApprovalRulesTest", "m2room.api.SerialWorkflowTest", "m2room.api.WorkflowSchedulingTest",
            "m2room.api.RoomBookingPermissionTest", "m2room.api.ClaimConfirmationTest", "m2room.api.VersionCompatibilityTest"]),
    "notify": ("d-notify", ["dnotify.application.InboxService", "dnotify.application.RetryPolicy",
                           "dnotify.application.ScheduledDispatcher"],
               ["dnotify.InboxTest", "dnotify.RetryOutboxTest", "dnotify.ScheduledDispatchTest",
                "dnotify.ScheduledFailureRecoveryTest"]),
}
# 分区保留原始 M2 类和测试，每个目标类仍需通过 80% 阈值。
for part, target in {"rule": "ApprovalRuleSelector", "writer": "BookingApprovalWriter",
                     "nodes": "WorkflowNodes"}.items():
    STAGES["m2-" + part] = (STAGES["m2"][0], ["m2room.application." + target], STAGES["m2"][2])
STAGES["m1-followup"] = (STAGES["m1"][0], STAGES["m1"][1],
                         STAGES["m1"][2] + ["m1seat.RoomClaimBoundaryHttpTest"])
STAGES["m2-writer-followup"] = (STAGES["m2-writer"][0], STAGES["m2-writer"][1],
                               STAGES["m2-writer"][2] + ["m2room.api.ApprovalWriterBoundaryTest"])
STAGES["notify-followup"] = (STAGES["notify"][0], STAGES["notify"][1], STAGES["notify"][2] + [
    "dnotify.InboxBoundaryHttpTest", "dnotify.RetryPolicyBoundaryTest",
    "dnotify.ScheduledRoutingBoundaryTest", "dnotify.ScheduledSmtpBoundaryTest"])


def run_bounded(command, root, logfile, budget):
    """即使 Maven 已退出，仍清理该次运行留下的全部子进程。"""
    with logfile.open("w") as log:
        process = subprocess.Popen(command, cwd=root, stdout=log, stderr=subprocess.STDOUT,
                                   start_new_session=True)
        try:
            return process.wait(timeout=budget)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait(timeout=10)
            return 124
        finally:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--mvn", required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    stage = os.environ.get("PIT_STAGE", "")
    if stage not in STAGES:
        raise ValueError("FIXED_PIT_STAGE_REQUIRED")
    evidence = Path(os.environ.get("PIT_EVIDENCE", "")).resolve()
    if not os.environ.get("PIT_EVIDENCE") or evidence == root or root in evidence.parents:
        raise ValueError("EXTERNAL_FRESH_EVIDENCE_REQUIRED")
    if evidence.exists() or evidence.is_symlink():
        raise ValueError("EVIDENCE_ALREADY_EXISTS")
    budget = int(os.environ.get("PIT_BUDGET_SECONDS", "900"))
    if not 30 <= budget <= 900:
        raise ValueError("STAGE_BUDGET_30_TO_900_REQUIRED")
    threads = int(os.environ.get("PIT_THREADS", "1"))
    if threads not in (1, 2):
        raise ValueError("PIT_WORKERS_ONE_OR_TWO_REQUIRED")
    prepare_budget = int(os.environ.get("PIT_PREPARE_BUDGET_SECONDS", "600"))
    if not 30 <= prepare_budget <= 900:
        raise ValueError("PREPARE_BUDGET_30_TO_900_REQUIRED")
    temp_directory = Path(os.environ.get("TMPDIR") or tempfile.gettempdir()).resolve()
    if not temp_directory.is_dir() or any(character in str(temp_directory) for character in ",\n\r"):
        raise ValueError("VALID_JVM_TEMP_DIRECTORY_REQUIRED")
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
    dirty = subprocess.check_output(["git", "diff", "--name-only", "HEAD"], cwd=root, text=True).splitlines()
    if any(item.startswith("services/") or item == "pom.xml" for item in dirty):
        raise ValueError("COMMITTED_BUSINESS_BASELINE_REQUIRED")
    evidence.mkdir(mode=0o700, parents=True)
    service, classes, tests = STAGES[stage]
    classes, tests = [PREFIX + item for item in classes], [PREFIX + item for item in tests]
    preparation = [os.sys.executable, "-B", "tests/quality/prepare_pit.py",
                   "--service", service, "--evidence", str(evidence), "--mvn", args.mvn]
    prepare_code = run_bounded(preparation, root, evidence / "prepare.log", prepare_budget)
    if prepare_code:
        reason = "PIT_PREPARATION_TIMEOUT" if prepare_code == 124 else "PIT_PREPARATION_FAILED"
        result = {"status": "FAILED", "reasons": [reason], "stage": stage, "commit": commit,
                  "processExit": prepare_code, "prepareBudgetSeconds": prepare_budget}
        (evidence / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
        print(json.dumps(result))
        return 1
    command = shlex.split(args.mvn) + [
        "-B", "-ntp", "-f", str(evidence / "pom.xml"), "test-compile",
        "org.pitest:pitest-maven:1.15.3:mutationCoverage",
        "-DtargetClasses=" + ",".join(classes), "-DtargetTests=" + ",".join(tests),
        "-DmutationThreshold=80", "-Dthreads=" + str(threads), "-DoutputFormats=XML,HTML",
        "-DreportsDirectory=" + str(evidence / "report"), "-DtimestampedReports=false",
        "-DjvmArgs=-Djava.io.tmpdir=" + str(temp_directory) + ",-Dapi.version=1.44",
        "-Djunit.jupiter.tempdir.basedir=" + str(temp_directory),
        "-DtimeoutConstant=60000", "-DmutationUnitSize=1",
    ]
    metadata = {"stage": stage, "commit": commit, "classes": classes, "tests": tests,
                "command": command, "budgetSeconds": budget, "prepareBudgetSeconds": prepare_budget,
                "threads": threads,
                "pitVersion": "1.15.3", "junit5Plugin": "1.2.1"}
    (evidence / "run.json").write_text(json.dumps(metadata, indent=2) + "\n")
    started = time.monotonic()
    code = run_bounded(command, root, evidence / "pit.log", budget)
    try:
        result = summarize(evidence / "report/mutations.xml", classes, code)
    except ValueError as error:
        result = {"status": "FAILED", "reasons": [str(error)]}
    result.update({"processExit": code, "elapsedSeconds": round(time.monotonic() - started, 2),
                   "stage": stage, "commit": commit})
    (evidence / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps({key: value for key, value in result.items() if key != "survivors"}))
    return 0 if result["status"] == "PASSED" else 1


if __name__ == "__main__":
    raise SystemExit(main())
