"""Conservative field compatibility policy, not a general schema inclusion proof."""
from document import canonical, operations

ANNOTATIONS = {"title", "description", "default", "examples", "example", "deprecated", "$comment",
               "$schema", "$id"}
SCHEMA_KEYS = {"type", "properties", "required", "items", "additionalProperties", "enum", "const",
               "allOf", "anyOf", "oneOf", "not", "if", "then", "else", "minimum", "maximum",
               "exclusiveMinimum", "exclusiveMaximum", "minLength", "maxLength", "pattern",
               "minItems", "maxItems", "uniqueItems", "format", "minProperties", "maxProperties",
               "readOnly", "writeOnly"}


def semantic(value):
    if isinstance(value, dict):
        result = {}
        for key, item in value.items():
            if key == "properties":
                result[key] = {name: semantic(child) for name, child in item.items()}
            elif key in ("const", "enum", "required"):
                result[key] = item
            elif key not in ANNOTATIONS and not key.startswith("x-"):
                result[key] = semantic(item)
        return result
    if isinstance(value, list):
        return [semantic(item) for item in value]
    return value


def directional(schema, direction):
    if not isinstance(schema, dict):
        return schema
    value = {**schema}
    if "properties" in value:
        omitted = "readOnly" if direction == "request" else "writeOnly"
        properties = {key: item for key, item in value["properties"].items()
                      if not isinstance(item, dict) or not item.get(omitted, False)}
        value["properties"] = properties
        removed = schema["properties"].keys() - properties.keys()
        value["required"] = [key for key in value.get("required", []) if key not in removed]
    return value


class Difference:
    def __init__(self):
        self.breaking = []
        self.unsupported = []

    def issue(self, direction, location, reason, unknown=False):
        target = self.unsupported if unknown else self.breaking
        item = {"direction": direction, "location": location, "reason": reason}
        if item not in target:
            target.append(item)

    def schema(self, old, new, direction, location):
        # Unknown constraints anywhere in the changed schema cannot be certified,
        # including a newly added optional field that does not enter common fields.
        from validation import audit
        for issue in [*audit(old, location), *audit(new, location)]:
            self.issue(direction, issue["location"], issue["rule"], True)
        old, new = directional(old, direction), directional(new, direction)
        if semantic(old) == semantic(new):
            return
        if isinstance(old, bool) or isinstance(new, bool):
            self.issue(direction, location, "BOOLEAN_SCHEMA_CHANGED")
            return
        for key in (old.keys() | new.keys()) - SCHEMA_KEYS - ANNOTATIONS:
            if not key.startswith("x-") and old.get(key) != new.get(key):
                self.issue(direction, location, "UNKNOWN_CONSTRAINT_CHANGED:" + key, True)
        if old.get("type") != new.get("type"):
            # Type arrays are sets; a reordered null union is unchanged.
            left, right = old.get("type"), new.get("type")
            if not (isinstance(left, list) and isinstance(right, list) and set(left) == set(right)):
                self.issue(direction, location, "TYPE_CHANGED")
        before, after = old.get("properties", {}), new.get("properties", {})
        for name in before.keys() - after.keys():
            self.issue(direction, location + "/properties/" + name, "FIELD_REMOVED")
        required_old, required_new = set(old.get("required", [])), set(new.get("required", []))
        for name in required_old ^ required_new:
            self.issue(direction, location + "/required/" + name, "REQUIRED_CHANGED")
        for name in before.keys() & after.keys():
            self.schema(before[name], after[name], direction, location + "/properties/" + name)
        if "enum" in old or "enum" in new:
            left = {canonical(item) for item in old.get("enum", [])}
            right = {canonical(item) for item in new.get("enum", [])}
            if ("enum" in new and ("enum" not in old or left - right)
                    or direction == "response" and "enum" in old and ("enum" not in new or right - left)):
                self.issue(direction, location, "ENUM_DOMAIN_CHANGED")
        if old.get("const") != new.get("const") or ("const" in old) != ("const" in new):
            self.issue(direction, location, "CONST_CHANGED")
        for key in ("readOnly", "writeOnly"):
            if old.get(key, False) != new.get(key, False):
                self.issue(direction, location, "DIRECTION_ANNOTATION_CHANGED")
        if old.get("items") != new.get("items"):
            self.schema(old.get("items", True), new.get("items", True), direction, location + "/items")
        for key in ("allOf", "anyOf", "oneOf"):
            left, right = old.get(key, []), new.get(key, [])
            if len(left) != len(right):
                self.issue(direction, location + "/" + key, "COMPOSITION_CHANGED", True)
            else:
                # Exact reorder is compatible; changed branches keep their original positions.
                if sorted(map(canonical, semantic(left))) != sorted(map(canonical, semantic(right))):
                    for index, (before_branch, after_branch) in enumerate(zip(left, right)):
                        self.schema(before_branch, after_branch, direction, f"{location}/{key}/{index}")
        for key in ("not", "if", "then", "else"):
            if semantic(old.get(key)) != semantic(new.get(key)):
                self.issue(direction, location + "/" + key, "CONDITIONAL_CHANGED", True)
        for key in ("minimum", "exclusiveMinimum", "minLength", "minItems", "minProperties"):
            self.bound(old, new, key, direction, location, lower=True)
        for key in ("maximum", "exclusiveMaximum", "maxLength", "maxItems", "maxProperties"):
            self.bound(old, new, key, direction, location, lower=False)
        for key in ("pattern", "format"):
            if old.get(key) != new.get(key):
                self.issue(direction, location + "/" + key, "STRING_CONSTRAINT_CHANGED")
        if old.get("uniqueItems", False) != new.get("uniqueItems", False):
            if (direction == "request" and new.get("uniqueItems")
                    or direction == "response" and old.get("uniqueItems")):
                self.issue(direction, location, "UNIQUENESS_CHANGED")
        left, right = old.get("additionalProperties", True), new.get("additionalProperties", True)
        if left != right:
            if isinstance(left, dict) or isinstance(right, dict):
                self.schema(left, right, direction, location + "/additionalProperties")
            elif direction == "request" and right is False or direction == "response" and left is False:
                self.issue(direction, location, "ADDITIONAL_PROPERTIES_CHANGED")

    def bound(self, old, new, key, direction, location, lower):
        infinity = float("-inf") if lower else float("inf")
        left, right = old.get(key, infinity), new.get(key, infinity)
        narrowing = right > left if lower else right < left
        widening = right < left if lower else right > left
        if direction == "request" and narrowing or direction == "response" and widening:
            self.issue(direction, location + "/" + key, "BOUND_CHANGED")

    def content(self, old, new, direction, location):
        for media, before in old.items():
            if media not in new:
                self.issue(direction, location + "/" + media, "MEDIA_TYPE_REMOVED")
            else:
                self.schema(before.get("schema", True), new[media].get("schema", True),
                            direction, location + "/" + media)

    def documents(self, old, new):
        before_ops, after_ops = operations(old), operations(new)
        for (path, method), before in before_ops.items():
            location = method.upper() + " " + path
            if (path, method) not in after_ops:
                self.issue("operation", location, "OPERATION_REMOVED")
                continue
            after = after_ops[(path, method)]
            before_params = {(item["in"], item["name"]): item for item in before["parameters"]}
            after_params = {(item["in"], item["name"]): item for item in after["parameters"]}
            for name, item in before_params.items():
                pos = location + "/parameter/" + "/".join(name)
                if name not in after_params:
                    self.issue("request", pos, "PARAMETER_REMOVED")
                else:
                    following = after_params[name]
                    if item.get("required", False) != following.get("required", False):
                        self.issue("request", pos, "REQUIRED_CHANGED")
                    for key in ("style", "explode", "allowReserved"):
                        if item.get(key) != following.get(key):
                            self.issue("request", pos, "SERIALIZATION_CHANGED")
                    self.schema(item.get("schema", True), following.get("schema", True), "request", pos)
            for name in after_params.keys() - before_params.keys():
                if after_params[name].get("required", False):
                    self.issue("request", location + "/parameter/" + "/".join(name), "REQUIRED_PARAMETER_ADDED")
            before_body, after_body = before.get("requestBody", {}), after.get("requestBody", {})
            if before_body.get("required", False) != after_body.get("required", False):
                self.issue("request", location + "/body", "REQUIRED_CHANGED")
            self.content(before_body.get("content", {}), after_body.get("content", {}), "request", location + "/body")
            for status, response in before.get("responses", {}).items():
                following = after.get("responses", {}).get(status)
                pos = location + "/response/" + str(status)
                if following is None:
                    self.issue("response", pos, "RESPONSE_STATUS_REMOVED")
                else:
                    self.content(response.get("content", {}), following.get("content", {}), "response", pos)
                    for name, header in response.get("headers", {}).items():
                        after_header = following.get("headers", {}).get(name)
                        if after_header is None:
                            self.issue("response", pos + "/header/" + name, "HEADER_REMOVED")
                        else:
                            self.schema(header.get("schema", True), after_header.get("schema", True),
                                        "response", pos + "/header/" + name)
        return {"breaking": self.breaking, "unsupported": self.unsupported}
