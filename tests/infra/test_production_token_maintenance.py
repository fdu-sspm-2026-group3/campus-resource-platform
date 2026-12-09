"""REQ-P-032：审核绑定、配置漂移和真实登录续期的限制。"""
from base64 import urlsafe_b64encode
import copy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib
import json
from pathlib import Path
import sys
import threading
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
from identity_secret_files import Api, Failure
from identity_credentials import ENV_NAMES


class MaintenanceTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("production_token_maintenance")
        self.manifest = {"version": "v1.0.0", "commit": "a" * 40, "runId": 123,
                         "images": {s: s + "@sha256:" + "b" * 64
                                    for s in (*ENV_NAMES, "d-identity", "d-notify", "web")}}
        self.record = {"status": "VERIFIED", "runId": "platform123",
                       "handoff": {"release": {"manifest": self.manifest}}}
        self.actual = dict(self.manifest, volume="csp-prod-pgdata")
        self.accounts = {s: {"environment": "prod", "stage": "active", "service": s,
                             "id": n + 10, "username": "service." + s, "password": "fixture",
                             "permissions": ["AUDIT_SUBMIT"]}
                         for n, s in enumerate(ENV_NAMES)}
        self.models = {s: {"name": "csp-prod", "services": {s: {
            "image": self.manifest["images"][s], "environment": {
                **{key: "old.fixture.token" for key in ENV_NAMES[s]},
                "M1_M2_SERVICE_SUBJECT": "12", "LITERAL": "dollar$fixture\nnext"},
            "command": ["java", "-jar", "app.jar"], "mem_limit": 100000,
            "networks": {"csp": {"aliases": [s]}}}}} for s in ENV_NAMES}

    def registration(self):
        return self.mod.registration(self.record, self.actual, self.models, self.accounts)

    def response(self, service="m1-seat"):
        account = self.accounts[service]
        claims = {"sub": str(account["id"]), "service": service,
                  "exp": int(time.time()) + 3600, "permissions": ["AUDIT_SUBMIT"]}
        encoded = urlsafe_b64encode(json.dumps(claims).encode()).decode().rstrip("=")
        return {"accessToken": "header." + encoded + ".signature", "expiresIn": 3600,
                "user": {"id": account["id"], "service": service, "permissions": ["AUDIT_SUBMIT"]}}

    def test_req_p_032_registration_requires_verified_current_version_and_all_consumers(self):
        result = self.registration()
        self.assertEqual(self.manifest, result["manifest"])
        self.assertEqual(set(ENV_NAMES), set(result["models"]))
        self.assertEqual("platform123", result["codeartsRun"])
        for changed in ("approval", "version", "consumer", "account"):
            with self.subTest(changed=changed):
                record, actual = copy.deepcopy(self.record), copy.deepcopy(self.actual)
                models, accounts = copy.deepcopy(self.models), copy.deepcopy(self.accounts)
                if changed == "approval":
                    record["status"] = "APPLIED"
                elif changed == "version":
                    actual["version"] = "v1.0.1"
                elif changed == "consumer":
                    models.pop("m2-room")
                else:
                    accounts["m3-ticket"]["environment"] = "test"
                with self.assertRaises(Failure):
                    self.mod.registration(record, actual, models, accounts)

    def test_req_p_032_renewal_changes_only_registered_token_slots(self):
        registered = self.registration()
        current = self.models["m1-seat"]
        response = self.response()
        desired, expiry = self.mod.desired(registered, "m1-seat", response, current)
        self.assertGreater(expiry, time.time())
        expected = copy.deepcopy(current)
        for key in ENV_NAMES["m1-seat"]:
            expected["services"]["m1-seat"]["environment"][key] = response["accessToken"]
        self.assertEqual(expected, desired)
        self.assertEqual("old.fixture.token",
                         current["services"]["m1-seat"]["environment"]["D_IDENTITY_AUDIT_TOKEN"])

    def test_req_p_032_drift_wrong_identity_permissions_or_expiry_reject_before_rebuild(self):
        registered = self.registration()
        for changed in ("command", "subject", "image", "permission", "expiry", "id"):
            with self.subTest(changed=changed):
                current, response = copy.deepcopy(self.models["m1-seat"]), self.response()
                model = current["services"]["m1-seat"]
                if changed == "command":
                    model["command"] = ["other"]
                elif changed == "subject":
                    model["environment"]["M1_M2_SERVICE_SUBJECT"] = "999"
                elif changed == "image":
                    model["image"] = "new:latest"
                elif changed == "permission":
                    response["user"]["permissions"].append("IDENTITY_MANAGE")
                elif changed == "expiry":
                    claims = {"sub": "10", "service": "m1-seat", "exp": 1, "permissions": ["AUDIT_SUBMIT"]}
                    encoded = urlsafe_b64encode(json.dumps(claims).encode()).decode().rstrip("=")
                    response["accessToken"] = "header." + encoded + ".signature"
                else:
                    response["user"]["id"] = 999
                with self.assertRaises(Failure):
                    self.mod.desired(registered, "m1-seat", response, current)

    def test_req_p_032_actual_http_login_is_used_and_bad_response_never_rebuilds(self):
        outer = self
        seen = []

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                seen.append((self.path, body, self.headers.get("Idempotency-Key")))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(outer.response()).encode())

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        api = Api("http://127.0.0.1:" + str(server.server_address[1]) + "/api/d/identity/v1")
        response = self.mod.login(api, self.accounts["m1-seat"])
        model, _ = self.mod.desired(self.registration(), "m1-seat", response, self.models["m1-seat"])
        self.assertEqual(1, len(seen))
        self.assertEqual("/api/d/identity/v1/auth/login", seen[0][0])
        self.assertEqual("WEB", seen[0][1]["channel"])
        self.assertEqual(self.accounts["m1-seat"]["username"], seen[0][1]["username"])
        self.assertTrue(seen[0][2])
        self.assertEqual(response["accessToken"],
                         model["services"]["m1-seat"]["environment"]["D_NOTIFY_M1_TOKEN"])


if __name__ == "__main__":
    unittest.main()
