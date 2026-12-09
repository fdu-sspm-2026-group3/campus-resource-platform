"""固定已审核版本的生产服务令牌维护，不接受版本或配置覆盖。"""
from base64 import urlsafe_b64decode
import copy
import hashlib
import json
import time
import uuid
from codearts_pipeline import matches
from identity_credentials import ENV_NAMES
from identity_secret_files import Failure, TOKEN_FORMAT

CONSUMERS = tuple(ENV_NAMES)


def identity(account):
    if (account.get("environment") != "prod" or account.get("stage") != "active"
            or account.get("service") not in CONSUMERS or type(account.get("id")) is not int
            or account["id"] < 1 or not isinstance(account.get("username"), str)
            or not isinstance(account.get("password"), str) or not account["password"]
            or not isinstance(account.get("permissions"), list)
            or not account["permissions"] or any(p not in {
                "AUDIT_SUBMIT", "IDENTITY_AUTHORIZE_ANY", "SEAT_STATE_HISTORY_READ"}
                for p in account["permissions"])):
        raise Failure("PRODUCTION_MAINTENANCE_IDENTITY_INVALID")
    return {key: copy.deepcopy(account[key]) for key in ("id", "username", "service", "permissions")} | {
        "passwordDigest": hashlib.sha256(account["password"].encode()).hexdigest()}


def without_tokens(model, service):
    result = copy.deepcopy(model)
    try:
        env = result["services"][service]["environment"]
        if any(key not in env for key in ENV_NAMES[service]):
            raise KeyError()
        for key in ENV_NAMES[service]:
            env.pop(key)
    except (KeyError, TypeError):
        raise Failure("PRODUCTION_MAINTENANCE_CONFIGURATION_INVALID") from None
    return result


def registration(record, actual, models, accounts):
    manifest = record["handoff"]["release"]["manifest"]
    if (record.get("status") != "VERIFIED" or not matches(actual, manifest)
            or actual.get("volume") != "csp-prod-pgdata"
            or set(models) != set(CONSUMERS) or set(accounts) != set(CONSUMERS)):
        raise Failure("PRODUCTION_MAINTENANCE_VERIFIED_RELEASE_REQUIRED")
    identities = {}
    for service in CONSUMERS:
        if accounts[service].get("service") != service:
            raise Failure("PRODUCTION_MAINTENANCE_IDENTITY_INVALID")
        identities[service] = identity(accounts[service])
        without_tokens(models[service], service)
    return {"schemaVersion": 1, "codeartsRun": record["runId"],
            "manifest": copy.deepcopy(manifest), "models": copy.deepcopy(models),
            "identities": identities}


def login(api, account):
    return api.call("/auth/login", {"username": account["username"], "password": account["password"],
                                   "channel": "WEB"}, key=str(uuid.uuid4()))


def checked_response(response, account):
    try:
        token = response["accessToken"]
        if not isinstance(token, str) or not TOKEN_FORMAT.fullmatch(token):
            raise ValueError()
        encoded = token.split(".")[1]
        claims = json.loads(urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
        subject, expiry, ttl = int(claims["sub"]), claims["exp"], response["expiresIn"]
        if (subject != account["id"] or response["user"]["id"] != subject
                or claims.get("service") != account["service"]
                or sorted(response["user"]["permissions"]) != sorted(account["permissions"])
                or sorted(claims["permissions"]) != sorted(account["permissions"])
                or type(expiry) is not int or expiry < time.time() + 180
                or type(ttl) is not int or ttl < 180 or expiry > time.time() + ttl + 30):
            raise ValueError()
        return token, expiry
    except (KeyError, ValueError, TypeError, UnicodeError):
        raise Failure("PRODUCTION_MAINTENANCE_TOKEN_INVALID") from None


def desired(registered, service, response, current):
    if service not in CONSUMERS:
        raise Failure("PRODUCTION_MAINTENANCE_CONSUMER_INVALID")
    if without_tokens(current, service) != without_tokens(registered["models"][service], service):
        raise Failure("PRODUCTION_MAINTENANCE_CONFIGURATION_DRIFT")
    token, expiry = checked_response(response, registered["identities"][service])
    result = copy.deepcopy(current)
    for key in ENV_NAMES[service]:
        result["services"][service]["environment"][key] = token
    return result, expiry
