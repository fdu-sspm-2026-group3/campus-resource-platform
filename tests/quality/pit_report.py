"""Parse actual PIT XML; worker failures and timeouts are never credited as kills."""
import argparse
from collections import Counter
import json
from pathlib import Path
import xml.etree.ElementTree as ET

STATUSES = {"KILLED", "SURVIVED", "NO_COVERAGE", "TIMED_OUT", "NON_VIABLE",
            "MEMORY_ERROR", "RUN_ERROR", "STARTED", "NOT_STARTED"}


def summarize(path, expected_classes, process_exit=0):
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as error:
        raise ValueError("PIT_XML_REQUIRED") from error
    mutations = root.findall("mutation")
    if root.tag != "mutations" or not mutations:
        raise ValueError("NONEMPTY_PIT_REPORT_REQUIRED")
    actual = {item.findtext("mutatedClass") for item in mutations}
    if actual != set(expected_classes):
        raise ValueError("EXACT_TARGET_CLASS_COVERAGE_REQUIRED")
    counts = Counter(item.get("status") for item in mutations)
    if not set(counts) <= STATUSES:
        raise ValueError("UNKNOWN_MUTATION_STATUS")
    survivors = []
    for item in mutations:
        if item.get("status") == "KILLED":
            continue
        survivors.append({
            "status": item.get("status"), "class": item.findtext("mutatedClass"),
            "method": item.findtext("mutatedMethod"), "line": int(item.findtext("lineNumber")),
            "mutator": item.findtext("mutator"), "description": item.findtext("description"),
        })
    total, killed = len(mutations), counts["KILLED"]
    reasons = []
    if (total - killed) * 5 > total:
        reasons.append("STRICT_KILL_RATE_BELOW_80")
    if set(counts) - {"KILLED", "SURVIVED", "NO_COVERAGE"}:
        reasons.append("UNRELIABLE_MUTATION_STATUS")
    if process_exit != 0:
        reasons.append("PIT_PROCESS_FAILED")
    return {
        "status": "FAILED" if reasons else "PASSED", "reasons": reasons,
        "total": total, "killed": killed, "survived": counts["SURVIVED"],
        "counts": dict(sorted(counts.items())), "unkilledRate": (total - killed) / total,
        "survivalRate": counts["SURVIVED"] / total, "survivors": survivors,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--xml", type=Path, required=True)
    parser.add_argument("--classes", required=True)
    parser.add_argument("--process-exit", type=int, default=0)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        result = summarize(args.xml, args.classes.split(","), args.process_exit)
    except ValueError as error:
        result = {"status": "FAILED", "reasons": [str(error)]}
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps({key: value for key, value in result.items() if key != "survivors"}))
    return 0 if result["status"] == "PASSED" else 1


if __name__ == "__main__":
    raise SystemExit(main())
