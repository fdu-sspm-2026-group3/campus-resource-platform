"""Resolve smoke URLs from OpenAPI server precedence without rewriting contracts."""
import argparse
import re
import sys
from urllib.parse import urljoin, urlsplit
import yaml
from document import ContractError, Loader, expand


def server_url(servers, env, origin):
    if not isinstance(servers, list) or not servers:
        raise ContractError("SERVER_LIST_REQUIRED")
    candidates = []
    for item in servers:
        url = item["url"]
        for name in re.findall(r"\{([^}]+)\}", url):
            variable = item.get("variables", {}).get(name, {})
            if "default" not in variable:
                raise ContractError("SERVER_VARIABLE_DEFAULT_REQUIRED")
            url = url.replace("{" + name + "}", str(variable["default"]))
        resolved = urljoin(origin + "/", url)
        parts = urlsplit(resolved)
        if (parts.scheme not in ("http", "https") or not parts.hostname or parts.username or parts.password
                or parts.query or parts.fragment or re.search(r"\s", resolved)):
            raise ContractError("INVALID_SERVER_URL")
        matches_origin = (parts.scheme, parts.netloc) == (urlsplit(origin).scheme, urlsplit(origin).netloc)
        matches_env = bool(re.match(re.escape(env) + r"(?:\b|（)", str(item.get("description", ""))))
        candidates.append((resolved, matches_origin, matches_env))
    for index in (1, 2):
        selected = [url for url, *flags in candidates if flags[index - 1]]
        if len(selected) == 1:
            return selected[0].rstrip("/")
    if len(candidates) == 1:
        return candidates[0][0].rstrip("/")
    raise ContractError("AMBIGUOUS_ENVIRONMENT_SERVERS")


def targets(document, rows, env, origin, fallback):
    for row in rows:
        method, path, declared404 = row.split()
        item = expand(document, document["paths"][path])
        operation = item[method.lower()]
        servers = operation.get("servers", item.get("servers", document.get("servers")))
        if servers is None and not fallback:
            raise ContractError("VERSIONED_OPERATION_SERVER_REQUIRED")
        base = server_url(servers, env, origin) if servers is not None else origin + fallback
        if not path.startswith("/") or re.search(r"\s", path):
            raise ContractError("INVALID_OPERATION_PATH")
        yield f"{method} {path} {declared404} {base}{path}"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--contract", required=True)
    parser.add_argument("--env", choices=("dev", "test", "prod"), required=True)
    parser.add_argument("--origin", required=True)
    parser.add_argument("--fallback", default="")
    args = parser.parse_args()
    try:
        with open(args.contract) as stream:
            document = yaml.load(stream, Loader=Loader)
        rows = [line for line in sys.stdin.read().splitlines() if line.strip()]
        print("\n".join(targets(document, rows, args.env, args.origin, args.fallback)))
        return 0
    except (ContractError, OSError, ValueError, TypeError, KeyError, yaml.YAMLError):
        print("CONTRACT_SERVER_RESOLUTION_FAILED", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
