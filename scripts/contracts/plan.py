"""Prepare a private read-only test plan; no login, deployment or business writes."""
import ipaddress
import json
import os
from pathlib import Path
import re
import stat
from urllib.parse import urlsplit
from document import ContractError, expand, load, operations
from runtime import private_json
from smoke_targets import server_url
from validation import audit, validate

READS = {"d-identity": "/me", "d-space": "/rooms", "d-notify": "/messages",
         "m1-seat": "/reservations", "m2-room": "/room-bookings", "m3-ticket": "/tickets"}


def origin(value):
    if not isinstance(value, str):
        raise ContractError("TEST_ORIGIN_REQUIRED")
    parsed = urlsplit(value)
    try:
        local = parsed.hostname == "localhost" or ipaddress.ip_address(parsed.hostname).is_loopback
    except (ValueError, TypeError):
        local = False
    if (parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username
            or parsed.password or parsed.path not in ("", "/") or parsed.query or parsed.fragment
            or parsed.scheme == "http" and not local or re.search(r"\s", value)):
        raise ContractError("UNSAFE_TEST_ORIGIN")
    parsed.port  # Reject invalid ports before any file is created.
    return value.rstrip("/")


def student_headers(value):
    headers = private_json(value)
    if (not isinstance(headers, dict) or any(not isinstance(key, str)
            or not re.fullmatch(r"[!#$%&'*+.^_`|~0-9A-Za-z-]+", key)
            or not isinstance(item, str) or "\r" in item or "\n" in item
            for key, item in headers.items())):
        raise ContractError("INVALID_STUDENT_HEADERS")
    lowered = {key.lower(): item for key, item in headers.items()}
    if len(lowered) != len(headers) or set(lowered) & {"host", "content-length", "transfer-encoding"}:
        raise ContractError("INVALID_STUDENT_HEADERS")
    if not re.fullmatch(r"Bearer [^\s]+", lowered.get("authorization", "")):
        raise ContractError("STUDENT_BEARER_REQUIRED")


def read_case(root, service, path, test_origin, case_id, status, headers=None, version="v1"):
    contract = root / "contracts" / (service + "." + version + ".yaml")
    document = load(contract)
    operation = operations(document).get((path, "get"))
    if operation is None:
        raise ContractError("READ_OPERATION_REQUIRED")
    response = operation.get("responses", {}).get(str(status), operation.get("responses", {}).get(status))
    schema = (response or {}).get("content", {}).get("application/json", {}).get("schema")
    if schema is None or audit(schema):
        raise ContractError("SUPPORTED_BODY_SCHEMA_REQUIRED")
    item = expand(document, document["paths"][path])
    servers = item["get"].get("servers", item.get("servers", document.get("servers")))
    base = server_url(servers, "test", test_origin)
    selected, requested = urlsplit(base), urlsplit(test_origin)
    if (selected.scheme, selected.netloc) != (requested.scheme, requested.netloc):
        raise ContractError("TEST_SERVER_ORIGIN_MISMATCH")
    query = {}
    for parameter in operation["parameters"]:
        if parameter["in"] == "query" and parameter["name"] in ("page", "size", "pageSize"):
            definition = parameter.get("schema", {})
            default = definition.get("default")
            if type(default) is not int or audit(definition) or validate(default, definition, "request"):
                raise ContractError("CONTRACT_PAGING_DEFAULT_REQUIRED")
            query[parameter["name"]] = default
        elif parameter.get("required") and parameter["in"] != "header":
            raise ContractError("EXPLICIT_READ_PARAMETER_REQUIRED")
    case = {"id": case_id, "contract": str(contract), "path": path, "method": "GET",
            "baseUrl": base, "expectStatus": [status]}
    if query:
        case["query"] = query
    if headers:
        case["headersFile"] = headers
    return case


def prepare():
    if os.environ.get("ENV") != "test":
        raise ContractError("EXPLICIT_TEST_ENV_REQUIRED")
    source = private_json(os.environ["CONTRACT_SCHEMA_PLAN_SOURCE"])
    if (not isinstance(source, dict) or type(source.get("version")) is not int
            or source["version"] != 1 or source.get("environment") != "test"
            or set(source) != {"version", "environment", "studentHeadersFile", "origins"}
            or not isinstance(source["origins"], dict) or set(source["origins"]) != set(READS)):
        raise ContractError("TEST_PLAN_SOURCE_REQUIRED")
    origins = {key: origin(value) for key, value in source["origins"].items()}
    headers = source["studentHeadersFile"]
    student_headers(headers)
    root = Path(os.environ.get("CONTRACT_SCHEMA_REPO_ROOT", Path(__file__).resolve().parents[2]))
    if not root.is_absolute():
        raise ContractError("ABSOLUTE_CONTRACT_ROOT_REQUIRED")
    cases = []
    for service, path in READS.items():
        cases.append(read_case(root, service, path, origins[service], service + "-success", 200, headers))
        cases.append(read_case(root, service, path, origins[service], service + "-unauthenticated", 401))
    cases.append(read_case(root, "d-identity", "/.well-known/jwks.json", origins["d-identity"], "public-jwks", 200))
    cases.append(read_case(root, "d-space", "/v2/consumer/rooms", origins["d-space"], "d-space-v2-success", 200, headers))
    for status, suffix in ((200, "success"), (401, "unauthenticated")):
        cases.append(read_case(root, "m2-room", "/room-bookings", origins["m2-room"],
                               "m2-room-v2-" + suffix, status, headers if status == 200 else None, "v2"))
    return {"version": 1, "cases": cases}


def create(value, plan):
    path = Path(value)
    if not path.is_absolute():
        raise ContractError("ABSOLUTE_NEW_PLAN_REQUIRED")
    for part in (path, *path.parents):
        if part.is_symlink() or (part / ".git").exists():
            raise ContractError("UNSAFE_PLAN_OUTPUT")
    parent = path.parent.stat()
    if parent.st_uid != os.getuid() or stat.S_IMODE(parent.st_mode) != 0o700:
        raise ContractError("UNSAFE_PLAN_OUTPUT")
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        with os.fdopen(descriptor, "w") as stream:
            os.fchmod(stream.fileno(), 0o600)
            stream.write(json.dumps(plan, ensure_ascii=False, indent=2) + "\n")
            stream.flush()
            os.fsync(stream.fileno())
    except BaseException:
        path.unlink()
        raise


def main():
    try:
        plan = prepare()
        create(os.environ["CONTRACT_SCHEMA_PLAN_OUTPUT"], plan)
        print(json.dumps({"result": "PLAN_CREATED", "cases": len(plan["cases"])}, sort_keys=True))
        return 0
    except (ContractError, OSError, KeyError, TypeError, ValueError):
        print(json.dumps({"error": "PLAN_NOT_CREATED"}))
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
