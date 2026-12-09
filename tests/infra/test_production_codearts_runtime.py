"""REQ-P-015/016：实际HTTP与容器元数据的版本、隔离和业务行核验。"""
import copy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib
import json
from pathlib import Path
import sys
import threading
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
from release_manifest import SERVICES, ReleaseError


class RuntimeTest(unittest.TestCase):
    def setUp(self):
        self.mod = importlib.import_module("codearts_runtime")
        self.manifest = {"schemaVersion": 1, "repository": "fdu-sspm-2026-group3/campus-resource-platform",
                         "version": "v0.4.17", "commit": "a" * 40, "runId": 123,
                         "images": {s: "ghcr.io/fdu-sspm-2026-group3/campus-resource-platform/"
                                    + s + "@sha256:" + "b" * 64 for s in SERVICES}}
        self.rows = {s: {"reservation": ["1", "2"]} for s in SERVICES if s != "web"}
        self.items = []
        for service in (*SERVICES, "postgres"):
            self.items.append({
                "Id": service, "Image": "sha256:" + "c" * 64,
                "Config": {"Image": self.manifest["images"].get(service, "postgres:16-alpine"),
                           "Labels": {"com.docker.compose.project": "csp-prod",
                                      "com.docker.compose.service": service}},
                "State": {"Running": True, "Health": {"Status": "healthy"}},
                "Mounts": ([{"Type": "volume", "Name": "csp-prod-pgdata",
                             "Destination": "/var/lib/postgresql/data"}]
                           if service == "postgres" else []),
            })
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path.endswith("health"):
                    data = {"status": "UP"}
                elif self.path == "/healthz" and outer.plain_web:
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(b"ok\n")
                    return
                else:
                    data = {"service": outer.service, "build": {"version": "0.0.1"},
                            "git": {"commit": {"id": outer.commit}},
                            "app": {"release": "v0.4.17"}}
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(data).encode())

            def log_message(self, *args):
                pass

        self.service, self.commit = "d-identity", self.manifest["commit"]
        self.plain_web = False
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        worker = threading.Thread(target=self.server.serve_forever, daemon=True)
        worker.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def test_req_p_015_real_http_requires_expected_service_release_and_commit(self):
        port = self.server.server_address[1]
        self.mod.backend("d-identity", port, self.manifest)
        self.commit = "d" * 40
        with self.assertRaisesRegex(ReleaseError, "CODEARTS_RUNNING_VERSION_MISMATCH"):
            self.mod.backend("d-identity", port, self.manifest)

    def test_req_p_015_runtime_requires_exact_seven_healthy_images_and_prod_volume(self):
        result = self.mod.checked(self.items, self.manifest, self.rows)
        self.assertEqual("csp-prod-pgdata", result["volume"])
        self.assertEqual(self.manifest["images"], result["images"])
        self.assertEqual(self.rows, result["databaseIds"])
        for field in ("image", "health", "volume", "duplicate"):
            items = copy.deepcopy(self.items)
            if field == "image":
                items[0]["Config"]["Image"] = "local:latest"
            elif field == "health":
                items[0]["State"]["Health"]["Status"] = "unhealthy"
            elif field == "volume":
                items[-1]["Mounts"][0]["Name"] = "csp-test-pgdata"
            else:
                items.append(copy.deepcopy(items[0]))
            with self.subTest(field=field), self.assertRaises(ReleaseError):
                self.mod.checked(items, self.manifest, self.rows)

    def test_req_p_016_database_snapshot_is_read_only_and_rejects_invalid_identifiers(self):
        sql = self.mod.rows_sql("reservation")
        self.assertIn("BEGIN READ ONLY", sql)
        self.assertIn("ORDER BY id", sql)
        self.assertIn('"reservation"', sql)
        for name in ('x";DROP TABLE users', "../test", "public.x", ""):
            with self.subTest(name=name), self.assertRaises(ReleaseError):
                self.mod.rows_sql(name)

    def test_req_p_015_empty_runtime_is_distinct_from_partial_deployment(self):
        self.assertIsNone(self.mod.checked([], None, {}))
        with self.assertRaises(ReleaseError):
            self.mod.checked(self.items[:1], None, {})

    def test_req_p_015_web_health_accepts_plain_text_and_rejects_wrong_body(self):
        with self.assertRaises(ReleaseError):
            self.mod.web(self.server.server_address[1])
        self.plain_web = True
        self.mod.web(self.server.server_address[1])

    def test_req_p_015_runtime_identity_requires_all_equal_oci_labels(self):
        def image(service):
            return {"RepoDigests": [self.manifest["images"][service]],
                    "Config": {"Labels": {
                        "org.opencontainers.image.source": "https://github.com/" + self.manifest["repository"],
                        "org.opencontainers.image.version": self.manifest["version"],
                        "org.opencontainers.image.revision": self.manifest["commit"]}}}
        metadata = {s: image(s) for s in SERVICES}
        self.assertEqual("v0.4.17", self.mod.image_manifest(self.items, metadata, 123)["version"])
        metadata["web"]["Config"]["Labels"]["org.opencontainers.image.revision"] = "e" * 40
        with self.assertRaises(ReleaseError):
            self.mod.image_manifest(self.items, metadata, 123)


if __name__ == "__main__":
    unittest.main()
