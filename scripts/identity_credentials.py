#!/usr/bin/env python3
"""P4 operator client. All secret values enter through protected files, never arguments."""
import base64
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
import uuid
from identity_secret_files import Api, Failure, TOKEN_FORMAT, locked, path_checked, read_json, update_environment, write_json

SERVICES = {"m1-seat", "m2-room", "m3-ticket", "d-space", "d-notify"}
GRANTS = {"AUDIT_SUBMIT", "IDENTITY_AUTHORIZE_ANY", "SEAT_STATE_HISTORY_READ"}
ENV_NAMES = {"m1-seat": ("D_IDENTITY_AUDIT_TOKEN", "M1_CHECKIN_CONFIG_TOKEN", "D_NOTIFY_M1_TOKEN"),
             "d-space": ("D_SPACE_AUDIT_TOKEN",),
             "m2-room": ("M2_SERVICE_TOKEN",),
             "m3-ticket": ("M3_SERVICE_TOKEN", "D_NOTIFY_M3_TOKEN", "M3_IDENTITY_SERVICE_TOKEN")}
ROOT = Path(__file__).resolve().parents[1]


class Client:
    def __init__(self):
        self.environment = os.getenv("IDENTITY_ENV") or "dev"
        if self.environment not in ("dev", "test", "prod"):
            raise Failure("INVALID_ENVIRONMENT")
        port = {"dev": 18084, "test": 28084, "prod": 38084}[self.environment]
        self.api = Api(os.getenv("IDENTITY_BASE_URL") or f"http://localhost:{port}/api/d/identity/v1")
        self.file = path_checked(os.getenv("IDENTITY_CREDENTIALS_FILE"), write=True)
        self.token_file = path_checked(os.getenv("IDENTITY_TOKEN_FILE") or self.file.with_suffix(".token.json"), write=True)
        raw_env = os.getenv("IDENTITY_TOKEN_ENV_FILE")
        self.env_file = path_checked(raw_env or self.file.with_suffix(".token.env"), write=True)
        outputs = {self.file, self.token_file, self.env_file}
        if len(outputs) != 3:
            raise Failure("SECRET_PATH_COLLISION")
        for name in ("IDENTITY_ADMIN_FILE", "IDENTITY_SOURCE_FILE"):
            source = os.getenv(name)
            if source and path_checked(source) in outputs:
                raise Failure("SECRET_PATH_COLLISION")

    def credentials(self):
        data = read_json(self.file)
        if data.get("environment") != self.environment:
            raise Failure("ENVIRONMENT_MISMATCH")
        if data.get("service") not in SERVICES:
            raise Failure("INVALID_SECRET_FILE")
        return data

    def login(self, username, password):
        response = self.api.call("/auth/login", {
            "username": username, "password": password, "channel": "WEB"}, key=str(uuid.uuid4()))
        if not isinstance(response, dict) or not isinstance(response.get("accessToken"), str):
            raise Failure("INVALID_RESPONSE")
        if not TOKEN_FORMAT.fullmatch(response["accessToken"]):
            raise Failure("INVALID_RESPONSE")
        return response

    def admin(self):
        data = read_json(os.getenv("IDENTITY_ADMIN_FILE"))
        if not isinstance(data.get("username"), str) or not isinstance(data.get("password"), str):
            raise Failure("INVALID_SECRET_FILE")
        if data.get("environment", self.environment) != self.environment:
            raise Failure("ENVIRONMENT_MISMATCH")
        return self.login(data["username"], data["password"])["accessToken"]

    def issue(self):
        raw = os.getenv("IDENTITY_GRANTS") or "AUDIT_SUBMIT"
        grants = json.loads(raw) if raw.startswith("[") else raw.split(",")
        if not isinstance(grants, list) or any(not isinstance(p, str) or p not in GRANTS for p in grants):
            raise Failure("INVALID_PARAMETERS")
        if len(set(grants)) != len(grants):
            raise Failure("INVALID_PARAMETERS")
        service, username = os.getenv("IDENTITY_SERVICE"), os.getenv("IDENTITY_USERNAME")
        if self.file.exists():
            data = self.credentials()
            if ((service and service != data["service"]) or (username and username != data["username"])
                    or os.getenv("IDENTITY_GRANTS") and sorted(grants) != data["permissions"]):
                raise Failure("INTENT_CHANGED")
            if data.get("stage") == "active":
                print("ALREADY_ISSUED_LOCAL")
                return
            if data.get("stage") != "pending":
                raise Failure("NOT_ACTIVE")
        else:
            if service not in SERVICES or not username or not re.fullmatch(r"[A-Za-z][A-Za-z0-9._-]{2,63}", username):
                raise Failure("INVALID_PARAMETERS")
            # The intent survives a lost response, including its generated password and request key.
            data = {"stage": "pending", "environment": self.environment, "username": username,
                    "password": secrets.token_urlsafe(32), "service": service,
                    "permissions": sorted(grants), "issueKey": str(uuid.uuid4())}
            write_json(self.file, data)
        token = self.admin()
        response = self.api.call("/admin/service-accounts", {
            key: data[key] for key in ("username", "password", "service", "permissions")},
            token=token, key=data["issueKey"])
        if (not isinstance(response, dict) or not isinstance(response.get("id"), int)
                or isinstance(response["id"], bool) or response["id"] <= 0 or response.get("username") != data["username"]
                or response.get("service") != data["service"]):
            raise Failure("SUBJECT_MISMATCH")
        data.update(stage="active", id=response["id"])
        write_json(self.file, data)
        print("ISSUED service=" + data["service"] + " id=" + str(data["id"]))

    def import_credentials(self):
        if self.file.exists():
            raise Failure("CREDENTIALS_ALREADY_EXIST")
        source = read_json(os.getenv("IDENTITY_SOURCE_FILE"))
        if source.get("environment", self.environment) != self.environment:
            raise Failure("ENVIRONMENT_MISMATCH")
        data = {key: source.get(key) for key in ("id", "username", "password", "service")}
        if (data["service"] not in SERVICES or not isinstance(data["id"], int)
                or isinstance(data["id"], bool) or data["id"] < 1
                or not isinstance(data["username"], str) or not isinstance(data["password"], str)):
            raise Failure("INVALID_SECRET_FILE")
        response = self.login(data["username"], data["password"])
        self.validate_token(response, data)
        permissions = response["user"].get("permissions", [])
        if not isinstance(permissions, list) or any(p not in GRANTS for p in permissions):
            raise Failure("INVALID_RESPONSE")
        data.update(stage="active", environment=self.environment, permissions=sorted(permissions))
        write_json(self.file, data)
        print("IMPORTED service=" + data["service"] + " id=" + str(data["id"]))

    def validate_token(self, response, data):
        token = response["accessToken"]
        try:
            encoded = token.split(".")[1]
            claims = json.loads(base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4)))
            expiry = claims["exp"]
            subject = int(claims["sub"])
            ttl = response["expiresIn"]
            if (subject != data["id"] or claims.get("service") != data["service"]
                    or response["user"]["id"] != subject):
                raise Failure("SUBJECT_MISMATCH")
            if (not isinstance(expiry, int) or isinstance(expiry, bool) or expiry <= time.time()
                    or not isinstance(ttl, int) or isinstance(ttl, bool) or ttl < 1):
                raise Failure("INVALID_RESPONSE")
        except (ValueError, KeyError, TypeError):
            raise Failure("INVALID_RESPONSE") from None
        result = {"accessToken": token, "expiresAt": expiry, "environment": self.environment,
                  "id": data["id"], "service": data["service"]}
        return result, ttl

    def renew(self):
        data = self.credentials()
        if data.get("stage") != "active":
            raise Failure("NOT_ACTIVE")
        response = self.login(data["username"], data["password"])
        result, ttl = self.validate_token(response, data)
        token = result["accessToken"]
        # Validate any existing environment before publishing either output.
        name = ENV_NAMES.get(data["service"])
        if name:
            update_environment(self.env_file, name, token)
        elif os.getenv("IDENTITY_TOKEN_ENV_FILE"):
            raise Failure("CONSUMER_NOT_WIRED")
        write_json(self.token_file, result)
        print("RENEWED service=" + data["service"] + " expiresAt=" + str(result["expiresAt"]))
        return result, ttl

    def revoke(self):
        data = self.credentials()
        if data.get("stage") not in ("active", "revoking", "revoked"):
            raise Failure("NOT_ACTIVE")
        if "revokeKey" not in data:
            data.update(stage="revoking", revokeKey=str(uuid.uuid4()))
            write_json(self.file, data)
        self.api.call("/admin/service-accounts/" + str(data["id"]), token=self.admin(),
                      key=data["revokeKey"], method="DELETE")
        data.pop("password", None)
        data["stage"] = "revoked"
        write_json(self.file, data)
        if data["service"] in ENV_NAMES:
            update_environment(self.env_file, ENV_NAMES[data["service"]], None)
        write_json(self.token_file, {"stage": "revoked", "id": data["id"], "service": data["service"]})
        print("REVOKED service=" + data["service"])

    def apply(self, service):
        if os.getenv("IDENTITY_APPLY") not in ("1", "yes"):
            return
        if service not in ENV_NAMES:
            raise Failure("CONSUMER_NOT_WIRED")
        command = ["make", "identity-apply-token", "ENV=" + self.environment,
                   "IDENTITY_SERVICE=" + service, "IDENTITY_TOKEN_ENV_FILE=" + str(self.env_file)]
        # Preserve explicitly selected jar/secret overlays when refreshing an existing deployment.
        if os.getenv("COMPOSE_FILES"):
            command.append("COMPOSE_FILES=" + os.environ["COMPOSE_FILES"])
        if subprocess.run(command, cwd=ROOT).returncode:
            raise Failure("APPLY_FAILED")

    def once(self, operation):
        with locked(self.file):
            if operation in ("issue", "import"):
                self.issue() if operation == "issue" else self.import_credentials()
                return None
            if operation == "revoke":
                self.revoke()
                data = self.credentials()
                result = None
            else:
                result, ttl = self.renew()
                data = result
        self.apply(data["service"])
        return (result, ttl) if result is not None else None

    def watch(self):
        cycles = int(os.getenv("IDENTITY_WATCH_CYCLES") or "0")
        if cycles < 0:
            raise Failure("INVALID_PARAMETERS")
        attempt, success = 0, True
        while cycles == 0 or attempt < cycles:
            attempt += 1
            try:
                result, ttl = self.once("renew")
                delay = max(.1, result["expiresAt"] - time.time() - min(60, max(1, ttl / 4)))
                success = True
            except Failure as failure:
                print(str(failure), file=sys.stderr)
                if str(failure) not in {"CONNECTION_FAILED", "HTTP_500", "HTTP_502", "HTTP_503", "HTTP_504"}:
                    raise
                delay, success = 5, False
            if cycles == 0 or attempt < cycles:
                time.sleep(delay)
        if not success:
            raise Failure("RENEWAL_FAILED")


def main():
    try:
        if len(sys.argv) != 2 or sys.argv[1] not in ("issue", "import", "renew", "revoke", "watch"):
            raise Failure("USAGE: issue|import|renew|revoke|watch")
        client = Client()
        if sys.argv[1] == "watch":
            client.watch()
        else:
            client.once(sys.argv[1])
    except Failure as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("INTERRUPTED", file=sys.stderr)
        return 130
    except Exception:
        print("CLIENT_ERROR", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
