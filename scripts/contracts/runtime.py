"""Opt-in HTTP acceptance against an explicit private plan, never automatic endpoint writes."""
import http.client
import ipaddress
import json
import math
import os
from pathlib import Path
import re
import ssl
import stat
import uuid
from urllib.parse import quote, urlencode, urlsplit
from document import ContractError, load, operations
from validation import audit, validate

LIMIT = 1_048_576


def pairs(items):
    result = {}
    for key, value in items:
        if key in result:
            raise ValueError()
        result[key] = value
    return result


def decode(text):
    def invalid(_):
        raise ValueError()
    def floating(value):
        number = float(value)
        if not math.isfinite(number):
            raise ValueError()
        return number
    return json.loads(text, object_pairs_hook=pairs, parse_constant=invalid, parse_float=floating)


def private_json(value):
    path = Path(value)
    if not path.is_absolute():
        raise ContractError("ABSOLUTE_PRIVATE_PLAN_REQUIRED")
    for part in (path, *path.parents):
        if part.is_symlink() or (part / ".git").exists():
            raise ContractError("UNSAFE_RUNTIME_FILE")
    file, parent = path.stat(), path.parent.stat()
    if (not stat.S_ISREG(file.st_mode) or file.st_uid != os.getuid() or file.st_nlink != 1
            or stat.S_IMODE(file.st_mode) not in (0o600, 0o400)
            or parent.st_uid != os.getuid() or stat.S_IMODE(parent.st_mode) != 0o700
            or file.st_size > LIMIT):
        raise ContractError("UNSAFE_RUNTIME_FILE")
    return decode(path.read_text())


def endpoint(case):
    base = urlsplit(case["baseUrl"])
    host = base.hostname
    try:
        loopback = host == "localhost" or ipaddress.ip_address(host).is_loopback
    except (ValueError, TypeError):
        loopback = host == "localhost"
    if (base.scheme not in ("http", "https") or not host or base.username or base.password
            or base.query or base.fragment or base.scheme == "http" and not loopback):
        raise ContractError("HTTPS_OR_LOOPBACK_REQUIRED")
    path = case["path"]
    for name in re.findall(r"\{([^}]+)\}", path):
        if name not in case.get("pathParams", {}):
            raise ContractError("PATH_PARAMETER_REQUIRED")
        path = path.replace("{" + name + "}", quote(str(case["pathParams"][name]), safe=""))
    if not path.startswith("/") or "?" in path or "#" in path:
        raise ContractError("INVALID_OPERATION_PATH")
    query = case.get("query", {})
    return base, base.path.rstrip("/") + path + ("?" + urlencode(query, doseq=True) if query else "")


def response_schema(operation, status, media):
    responses = operation.get("responses", {})
    response = responses.get(str(status), responses.get(status))
    if response is None:
        response = responses.get(str(status)[0] + "XX", responses.get("default"))
    if response is None:
        return None, "UNDECLARED_RESPONSE_STATUS"
    content = response.get("content", {})
    if not content:
        return {}, "NO_BODY_DECLARED"
    selected = content.get(media)
    if selected is None:
        return None, "UNDECLARED_RESPONSE_MEDIA"
    if "schema" not in selected:
        return None, "RESPONSE_SCHEMA_REQUIRED"
    return selected["schema"], ""


def case_result(case):
    case_id = case.get("id", "")
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,80}", case_id):
        raise ContractError("SAFE_CASE_ID_REQUIRED")
    result = {"id": case_id, "status": None, "errors": [], "unsupported": [], "classification": "unverified"}
    document = load(case["contract"])
    method = case["method"].lower()
    operation = operations(document).get((case["path"], method))
    if operation is None:
        raise ContractError("OPERATION_NOT_DECLARED")
    expected = case.get("expectStatus")
    if not isinstance(expected, list) or not expected or any(type(item) is not int or not 200 <= item <= 599 for item in expected):
        raise ContractError("EXPLICIT_EXPECTED_STATUS_REQUIRED")
    base, path = endpoint(case)
    headers = private_json(case["headersFile"]) if "headersFile" in case else {}
    if not isinstance(headers, dict) or any(not isinstance(key, str) or not re.fullmatch(r"[!#$%&'*+.^_`|~0-9A-Za-z-]+", key)
                                          or not isinstance(value, str)
                                          or "\r" in value or "\n" in value for key, value in headers.items()):
        raise ContractError("INVALID_HEADERS_FILE")
    if any(key.lower() in ("host", "content-length", "transfer-encoding") for key in headers):
        raise ContractError("UNSAFE_HEADER_OVERRIDE")
    headers.setdefault("X-Request-Id", str(uuid.uuid4()))
    body = None
    if method not in ("get", "head", "options"):
        if case.get("allowWrite") is not True:
            raise ContractError("WRITE_NOT_AUTHORIZED_IN_PLAN")
        if not any(key.lower() == "idempotency-key" and value.strip() for key, value in headers.items()):
            raise ContractError("IDEMPOTENCY_KEY_REQUIRED")
        request = operation.get("requestBody", {})
        schema = request.get("content", {}).get("application/json", {}).get("schema")
        if request.get("required") and "body" not in case:
            result["errors"] = [{"location": "$request", "rule": "REQUIRED_BODY"}]
            return result
        if "body" in case:
            if schema is None:
                raise ContractError("JSON_REQUEST_SCHEMA_REQUIRED")
            result["unsupported"] = audit(schema, "$request")
            if result["unsupported"]:
                return result
            result["errors"] = validate(case["body"], schema, "request", "$request")
            if result["errors"]:
                return result
            body = json.dumps(case["body"], allow_nan=False).encode()
            if len(body) > LIMIT:
                raise ContractError("REQUEST_BODY_TOO_LARGE")
            headers["Content-Type"] = "application/json"
    connection = None
    try:
        connection = (http.client.HTTPSConnection(base.hostname, base.port, timeout=5, context=ssl.create_default_context())
                      if base.scheme == "https" else http.client.HTTPConnection(base.hostname, base.port, timeout=5))
        connection.request(method.upper(), path, body=body, headers=headers)
        response = connection.getresponse()
        status = response.status
        result["status"] = status
        # No redirects or automatic retries, particularly for writes.
        data = response.read(LIMIT + 1)
        media = response.getheader("Content-Type", "").split(";", 1)[0].strip().lower()
        if status not in expected:
            result["errors"].append({"location": "$response", "rule": "UNEXPECTED_STATUS"})
        if len(data) > LIMIT:
            result["errors"].append({"location": "$response", "rule": "RESPONSE_BODY_TOO_LARGE"})
            return result
        schema, issue = response_schema(operation, status, media)
        if issue == "NO_BODY_DECLARED":
            if data:
                result["errors"].append({"location": "$response", "rule": "UNDECLARED_BODY"})
            elif status not in (204, 304) and method != "head":
                result["unsupported"].append({"location": "$response", "rule": "NO_RESPONSE_BODY_SCHEMA"})
            else:
                result["classification"] = "no_body"
            return result
        if issue:
            target = result["unsupported"] if issue == "RESPONSE_SCHEMA_REQUIRED" else result["errors"]
            target.append({"location": "$response", "rule": issue})
            return result
        if media != "application/json" and not media.endswith("+json"):
            result["unsupported"].append({"location": "$response", "rule": "ONLY_JSON_BODY_SUPPORTED"})
            return result
        result["unsupported"] = audit(schema)
        if result["unsupported"]:
            return result
        try:
            value = decode(data)
        except (ValueError, UnicodeError):
            result["errors"].append({"location": "$response", "rule": "INVALID_JSON_BODY"})
            return result
        result["errors"].extend(validate(value, schema))
        if not result["errors"]:
            result["classification"] = "success_body" if 200 <= status < 300 else "error_body"
        return result
    except (OSError, http.client.HTTPException):
        result["errors"].append({"location": "$response", "rule": "HTTP_NOT_COMPLETED"})
        return result
    finally:
        if connection:
            connection.close()


def run():
    plan_path = os.environ.get("CONTRACT_SCHEMA_RUNTIME_PLAN")
    if not plan_path:
        return {"error": "RUNTIME_PLAN_REQUIRED", "cases": [], "successBodies": 0, "errorBodies": 0}, 2
    plan = private_json(plan_path)
    cases = plan.get("cases") if isinstance(plan, dict) and plan.get("version") == 1 else None
    if not isinstance(cases, list) or not cases:
        return {"error": "EMPTY_RUNTIME_PLAN", "cases": [], "successBodies": 0, "errorBodies": 0}, 2
    if len(cases) > 200 or len({case.get("id") for case in cases}) != len(cases):
        raise ContractError("INVALID_CASE_COUNT_OR_DUPLICATE_ID")
    results = []
    for case in cases:
        try:
            results.append(case_result(case))
        except (ContractError, OSError, ValueError, KeyError, TypeError):
            results.append({"id": "invalid_case", "status": None, "errors": [],
                            "unsupported": [{"location": "$plan", "rule": "INVALID_OR_UNAUTHORIZED_CASE"}],
                            "classification": "unverified"})
    report = {"cases": results, "successBodies": sum(item["classification"] == "success_body" for item in results),
              "errorBodies": sum(item["classification"] == "error_body" for item in results),
              "noBodyResponses": sum(item["classification"] == "no_body" for item in results)}
    code = 2 if any(item["unsupported"] for item in results) else 1 if any(item["errors"] for item in results) else 0
    if (os.environ.get("CONTRACT_SCHEMA_REQUIRE_BODY_COVERAGE") == "1"
            and (not report["successBodies"] or not report["errorBodies"])):
        report["error"] = "SUCCESS_AND_ERROR_BODY_COVERAGE_REQUIRED"
        code = code or 1
    return report, code
