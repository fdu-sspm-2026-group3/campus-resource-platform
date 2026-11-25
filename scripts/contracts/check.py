"""CLI entry point for scoped OpenAPI compatibility and optional runtime body checks."""
import argparse
import json
from pathlib import Path
import subprocess
import sys
from document import ContractError, load, parse
from difference import Difference


def git(*args):
    return subprocess.check_output(["git", *args], text=True, stderr=subprocess.DEVNULL).strip()


def diff(args):
    if args.old or args.new:
        if not args.old or not args.new:
            raise ContractError("OLD_AND_NEW_REQUIRED")
        return Difference().documents(load(args.old), load(args.new))
    # Compare the branch's own ancestor, not unrelated additions on a moving base.
    base = git("merge-base", args.base, "HEAD")
    paths = git("diff", "--name-only", base, "--", "contracts").splitlines()
    result = {"breaking": [], "unsupported": [], "files": paths}
    for path in paths:
        if not path.endswith((".yaml", ".yml")):
            continue
        try:
            text = git("show", f"{base}:{path}")
        except subprocess.CalledProcessError:
            continue
        if not Path(path).exists():
            result["breaking"].append({"direction": "operation", "location": path, "reason": "CONTRACT_REMOVED"})
        else:
            report = Difference().documents(parse(text), load(path))
            for kind in ("breaking", "unsupported"):
                result[kind].extend({**item, "file": path} for item in report[kind])
    return result


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    compare = commands.add_parser("diff")
    compare.add_argument("--old")
    compare.add_argument("--new")
    compare.add_argument("--base", default="origin/main")
    commands.add_parser("runtime")
    args = parser.parse_args()
    try:
        if args.command == "runtime":
            from runtime import run
            result, status = run()
            print(json.dumps(result, ensure_ascii=False, sort_keys=True))
            return status
        result = diff(args)
        print(json.dumps(result, ensure_ascii=False, sort_keys=True))
        return 2 if result["unsupported"] else 1 if result["breaking"] else 0
    except (ContractError, OSError, subprocess.SubprocessError, KeyError, TypeError, ValueError):
        print(json.dumps({"error": "CONTRACT_CHECK_NOT_COMPLETED", "breaking": [], "unsupported": ["INVALID_OR_UNSUPPORTED_DOCUMENT"]}))
        return 2


if __name__ == "__main__":
    sys.exit(main())
