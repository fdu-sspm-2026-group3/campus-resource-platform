"""JSON Schema subset used by this repository; unsupported keywords fail closed."""
from datetime import date, datetime
import math
import re
from urllib.parse import urlsplit
import uuid
from document import canonical
from difference import ANNOTATIONS, SCHEMA_KEYS


def audit(schema, location="$"):
    if isinstance(schema, bool):
        return []
    if not isinstance(schema, dict):
        return [{"location": location, "rule": "INVALID_SCHEMA"}]
    result = [{"location": location, "rule": "UNSUPPORTED_KEYWORD:" + key}
              for key in schema.keys() - SCHEMA_KEYS - ANNOTATIONS if not key.startswith("x-")]
    kinds = schema.get("type", [])
    kinds = kinds if isinstance(kinds, list) else [kinds]
    if any(kind not in ("object", "array", "string", "integer", "number", "boolean", "null") for kind in kinds):
        result.append({"location": location, "rule": "INVALID_TYPE"})
    for key in ("required", "enum", "allOf", "anyOf", "oneOf"):
        if key in schema and not isinstance(schema[key], list):
            return [*result, {"location": location, "rule": "INVALID_SCHEMA_STRUCTURE:" + key}]
    if any(not isinstance(name, str) for name in schema.get("required", [])):
        result.append({"location": location, "rule": "INVALID_REQUIRED"})
    if "properties" in schema and not isinstance(schema["properties"], dict):
        return [*result, {"location": location, "rule": "INVALID_SCHEMA_PROPERTIES"}]
    for key in ("properties",):
        for name, child in schema.get(key, {}).items():
            result.extend(audit(child, location + "/" + key + "/" + name))
    for key in ("items", "additionalProperties", "not", "if", "then", "else"):
        if key in schema:
            result.extend(audit(schema[key], location + "/" + key))
    for key in ("allOf", "anyOf", "oneOf"):
        for index, child in enumerate(schema.get(key, [])):
            result.extend(audit(child, f"{location}/{key}/{index}"))
    if "pattern" in schema:
        try:
            re.compile(schema["pattern"])
        except (re.error, TypeError):
            result.append({"location": location, "rule": "UNSUPPORTED_PATTERN"})
    if schema.get("format") not in (None, "date", "date-time", "uuid", "int32", "int64", "email", "uri", "password"):
        result.append({"location": location, "rule": "UNSUPPORTED_FORMAT"})
    return result


def same(left, right):
    # JSON equality distinguishes booleans from numbers; numeric 1 and 1 are equal.
    if isinstance(left, bool) != isinstance(right, bool):
        return False
    if isinstance(left, (int, float)) and isinstance(right, (int, float)):
        return left == right
    if isinstance(left, dict) and isinstance(right, dict):
        return left.keys() == right.keys() and all(same(left[key], right[key]) for key in left)
    if isinstance(left, list) and isinstance(right, list):
        return len(left) == len(right) and all(same(a, b) for a, b in zip(left, right))
    return canonical(left) == canonical(right)


def matches(value, kind):
    return {
        "null": value is None, "boolean": isinstance(value, bool),
        "string": isinstance(value, str), "object": isinstance(value, dict),
        "array": isinstance(value, list),
        "number": isinstance(value, (int, float)) and not isinstance(value, bool),
        "integer": isinstance(value, int) and not isinstance(value, bool)
                   or isinstance(value, float) and math.isfinite(value) and value.is_integer(),
    }.get(kind, False)


def valid_format(value, kind):
    if kind in (None, "password"):
        return True
    if kind in ("int32", "int64"):
        bits = 32 if kind == "int32" else 64
        return matches(value, "integer") and -(2 ** (bits - 1)) <= value < 2 ** (bits - 1)
    if not isinstance(value, str):
        return True
    try:
        if kind == "date":
            return bool(re.fullmatch(r"\d{4}-\d{2}-\d{2}", value)) and date.fromisoformat(value).isoformat() == value
        if kind == "date-time":
            matched = re.fullmatch(
                r"(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.\d+)?(Z|[+-]\d{2}:\d{2})", value)
            # RFC3339 allows any positive fraction precision; Python 3.10 accepts only
            # three or six digits. The fraction cannot affect calendar/offset validity.
            return bool(matched) and datetime.fromisoformat(
                matched[1] + ("+00:00" if matched[2] == "Z" else matched[2])).tzinfo is not None
        if kind == "uuid":
            return str(uuid.UUID(value)) == value.lower()
        if kind == "email":
            return bool(re.fullmatch(r"[^@\s]+@[^@\s]+\.[^@\s]+", value))
        if kind == "uri":
            return bool(urlsplit(value).scheme) and not re.search(r"\s", value)
    except (ValueError, OverflowError):
        return False
    return False


def validate(value, schema, direction="response", location="$"):
    if schema is True:
        return []
    if schema is False:
        return [{"location": location, "rule": "FALSE_SCHEMA"}]
    errors = []

    def error(rule, suffix=""):
        errors.append({"location": location + suffix, "rule": rule})

    kinds = schema.get("type")
    if kinds and not any(matches(value, kind) for kind in (kinds if isinstance(kinds, list) else [kinds])):
        error("TYPE")
        return errors
    if "const" in schema and not same(value, schema["const"]):
        error("CONST")
    if "enum" in schema and not any(same(value, item) for item in schema["enum"]):
        error("ENUM")
    for branch in schema.get("allOf", []):
        errors.extend(validate(value, branch, direction, location))
    for key in ("anyOf", "oneOf"):
        if key in schema:
            count = sum(not validate(value, branch, direction, location) for branch in schema[key])
            if count == 0 or key == "oneOf" and count != 1:
                error(key.upper())
    if "not" in schema and not validate(value, schema["not"], direction, location):
        error("NOT")
    if "if" in schema:
        selected = "then" if not validate(value, schema["if"], direction, location) else "else"
        if selected in schema:
            errors.extend(validate(value, schema[selected], direction, location))
    if isinstance(value, dict):
        properties = schema.get("properties", {})
        omitted = "readOnly" if direction == "request" else "writeOnly"
        for name in schema.get("required", []):
            child = properties.get(name, {})
            if name not in value and not (isinstance(child, dict) and child.get(omitted, False)):
                error("REQUIRED", "/" + name)
        for name, item in value.items():
            if name in properties:
                child = properties[name]
                if isinstance(child, dict) and child.get(omitted):
                    error("DIRECTION_FORBIDDEN_FIELD", "/" + name)
                else:
                    errors.extend(validate(item, child, direction, location + "/" + name))
            else:
                errors.extend(validate(item, schema.get("additionalProperties", True), direction, location + "/<additional>"))
        if len(value) < schema.get("minProperties", 0):
            error("MIN_PROPERTIES")
        if len(value) > schema.get("maxProperties", float("inf")):
            error("MAX_PROPERTIES")
    if isinstance(value, list):
        if len(value) < schema.get("minItems", 0):
            error("MIN_ITEMS")
        if len(value) > schema.get("maxItems", float("inf")):
            error("MAX_ITEMS")
        if schema.get("uniqueItems") and any(same(item, other) for index, item in enumerate(value) for other in value[:index]):
            error("UNIQUE_ITEMS")
        for index, item in enumerate(value):
            errors.extend(validate(item, schema.get("items", True), direction, f"{location}/{index}"))
    if isinstance(value, str):
        if len(value) < schema.get("minLength", 0):
            error("MIN_LENGTH")
        if len(value) > schema.get("maxLength", float("inf")):
            error("MAX_LENGTH")
        if "pattern" in schema and not re.search(schema["pattern"], value):
            error("PATTERN")
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        if isinstance(value, float) and not math.isfinite(value):
            error("NONFINITE_NUMBER")
        if value < schema.get("minimum", float("-inf")):
            error("MINIMUM")
        if value > schema.get("maximum", float("inf")):
            error("MAXIMUM")
        if value <= schema.get("exclusiveMinimum", float("-inf")):
            error("EXCLUSIVE_MINIMUM")
        if value >= schema.get("exclusiveMaximum", float("inf")):
            error("EXCLUSIVE_MAXIMUM")
    if value is not None and not valid_format(value, schema.get("format")):
        error("FORMAT")
    return errors
