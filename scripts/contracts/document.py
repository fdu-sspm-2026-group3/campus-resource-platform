"""Local OpenAPI 3.1 loading and reference expansion; no remote resolution."""
import copy
import json
from pathlib import Path
import yaml


class ContractError(Exception):
    pass


class Loader(yaml.SafeLoader):
    pass


# OpenAPI dates and enum strings must remain JSON strings.
Loader.yaml_implicit_resolvers = copy.deepcopy(Loader.yaml_implicit_resolvers)
for first, resolvers in Loader.yaml_implicit_resolvers.items():
    Loader.yaml_implicit_resolvers[first] = [(tag, regex) for tag, regex in resolvers
                                           if tag != "tag:yaml.org,2002:timestamp"]


def mapping(loader, node, deep=False):
    result = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=deep)
        if key in result:
            raise ContractError("DUPLICATE_YAML_KEY")
        result[key] = loader.construct_object(value_node, deep=deep)
    return result


Loader.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, mapping)


def parse(text):
    try:
        document = yaml.load(text, Loader=Loader)
        if (not isinstance(document, dict) or not str(document.get("openapi", "")).startswith("3.1.")
                or not isinstance(document.get("paths"), dict)):
            raise ContractError("OPENAPI_31_DOCUMENT_REQUIRED")
        return document
    except (yaml.YAMLError, TypeError, ValueError):
        raise ContractError("INVALID_OPENAPI_YAML") from None


def load(path):
    return parse(Path(path).read_text())


def reference(document, ref):
    if not isinstance(ref, str) or not ref.startswith("#/"):
        raise ContractError("ONLY_LOCAL_JSON_POINTER_REFS_SUPPORTED")
    value = document
    try:
        for part in ref[2:].split("/"):
            key = part.replace("~1", "/").replace("~0", "~")
            value = value[int(key)] if isinstance(value, list) else value[key]
    except (KeyError, IndexError, TypeError, ValueError):
        raise ContractError("UNRESOLVED_LOCAL_REF") from None
    return value


def expand(document, value, stack=(), depth=0):
    if depth > 80:
        raise ContractError("SCHEMA_DEPTH_LIMIT")
    if isinstance(value, list):
        return [expand(document, item, stack, depth + 1) for item in value]
    if not isinstance(value, dict):
        return value
    if "$ref" in value:
        ref = value["$ref"]
        if ref in stack:
            raise ContractError("RECURSIVE_REFS_UNSUPPORTED")
        target = expand(document, reference(document, ref), (*stack, ref), depth + 1)
        siblings = {key: item for key, item in value.items() if key != "$ref"}
        if not siblings:
            return target
        siblings = expand(document, siblings, stack, depth + 1)
        # Schema $ref siblings are constraints, not an overriding object merge.
        if ref.startswith("#/components/schemas/"):
            return {"allOf": [target, siblings]}
        if not isinstance(target, dict):
            raise ContractError("INVALID_REFERENCE_OBJECT")
        return {**target, **siblings}
    return {key: expand(document, item, stack, depth + 1) for key, item in value.items()}


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


METHODS = {"get", "post", "put", "patch", "delete", "head", "options", "trace"}


def operations(document):
    result = {}
    for path, raw in document["paths"].items():
        item = expand(document, raw)
        for method in METHODS & item.keys():
            operation = item[method]
            parameters = { (value["in"], value["name"]): value
                           for value in [*item.get("parameters", []), *operation.get("parameters", [])] }
            result[(path, method)] = {**operation, "parameters": list(parameters.values())}
    return result
