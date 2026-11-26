"""REQ-P-032: resolve actual Compose overlays; never start an environment."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SERVICES = {
    "d-identity": "db_d_identity", "d-space": "db_d_space", "d-notify": "db_d_notify",
    "m1-seat": "db_m1", "m2-room": "db_m2", "m3-ticket": "db_m3",
}


class ComposeIsolationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.configs = {}
        # Use the committed template, not developer .env files containing secrets.
        with tempfile.TemporaryDirectory() as directory:
            for environment in ("dev", "test", "prod"):
                template = (ROOT / "infra/compose/.env.example").read_text()
                template = template.replace("POSTGRES_DB_SUFFIX=dev", "POSTGRES_DB_SUFFIX=" + environment)
                fixture = Path(directory) / (environment + ".env")
                fixture.write_text(template)
                child_env = dict(os.environ, POSTGRES_DB_SUFFIX=environment, SPRING_PROFILES_ACTIVE="dev", IMAGE_TAG="v1.2.3")
                child_env.update(M3_SUPERVISOR_USER_ID="912", M3_ESCALATION_DISPATCH_TIMEOUT="10m",
                                 M3_ESCALATION_REPAIR_TIMEOUT="2h")
                child_env.update(M3_IDENTITY_SERVICE_TOKEN="fixture-identity-token",
                                 M2_WORKFLOW_POLL_MS="9000", M2_LEGACY_TIMEOUT_MINUTES="45",
                                 SMTP_HOST="fixture.smtp.local", SMTP_PORT="2525",
                                 SMTP_FROM="notification@example.test", SMTP_STARTTLS="false")
                command = [
                    "docker", "compose", "--env-file", str(fixture), "-p", "csp-" + environment,
                    "-f", str(ROOT / "infra/compose/docker-compose.base.yml"),
                    "-f", str(ROOT / ("infra/compose/docker-compose." + environment + ".yml")),
                    "config", "--format", "json",
                ]
                result = subprocess.run(command, cwd=ROOT, env=child_env, capture_output=True, text=True)
                if result.returncode:
                    # Raw Compose config and its diagnostics may contain environment values.
                    raise RuntimeError("Compose configuration failed for " + environment)
                cls.configs[environment] = json.loads(result.stdout)

    def test_req_p_032_production_has_explicit_tag_images_and_no_inherited_application_build(self):
        production = self.configs["prod"]["services"]
        for service in (*SERVICES, "web"):
            with self.subTest(service=service):
                self.assertNotIn("build", production[service])
                self.assertEqual("ghcr.io/fdu-sspm-2026-group3/campus-resource-platform/"
                                 + service + ":v1.2.3", production[service].get("image"))

    def test_req_p_032_profiles_match_selected_environment_even_with_legacy_dev_template(self):
        for environment, config in self.configs.items():
            for service in SERVICES:
                with self.subTest(environment=environment, service=service):
                    self.assertEqual(environment, config["services"][service]["environment"]["SPRING_PROFILES_ACTIVE"])

    def test_req_p_032_all_database_names_match_selected_environment(self):
        for environment, config in self.configs.items():
            with self.subTest(environment=environment):
                self.assertEqual(environment, config["services"]["postgres"]["environment"]["DB_SUFFIX"])
                for service, database in SERVICES.items():
                    self.assertEqual(database + "_" + environment,
                                     config["services"][service]["environment"]["DB_NAME"])

    def test_req_x_007_m3_current_authorization_has_a_reachable_identity_address(self):
        for environment, config in self.configs.items():
            with self.subTest(environment=environment):
                self.assertEqual("http://d-identity:8080/api/d/identity/v1",
                                 config["services"]["m3-ticket"]["environment"].get("D_IDENTITY_BASE_URL"))

    def test_req_m3_004_all_environments_pass_explicit_escalation_configuration(self):
        for environment, config in self.configs.items():
            values = config["services"]["m3-ticket"]["environment"]
            with self.subTest(environment=environment):
                self.assertEqual("912", values.get("M3_SUPERVISOR_USER_ID"))
                self.assertEqual("10m", values.get("M3_ESCALATION_DISPATCH_TIMEOUT"))
                self.assertEqual("2h", values.get("M3_ESCALATION_REPAIR_TIMEOUT"))

    def test_req_d_002_notify_has_reachable_identity_and_jwks_configuration(self):
        for environment, config in self.configs.items():
            values = config["services"]["d-notify"]["environment"]
            with self.subTest(environment=environment):
                self.assertEqual("http://d-identity:8080/api/d/identity/v1", values.get("D_IDENTITY_BASE_URL"))
                self.assertEqual("http://d-identity:8080/api/d/identity/v1/.well-known/jwks.json",
                                 values.get("D_IDENTITY_JWKS_URI"))

    def test_req_d_007_business_consumers_use_school_compatible_master_data(self):
        for environment, config in self.configs.items():
            for service in ("m1-seat", "m2-room"):
                with self.subTest(environment=environment, service=service):
                    self.assertEqual("http://d-space:8080/api/d/space/v2/consumer",
                                     config["services"][service]["environment"].get("D_SPACE_BASE_URL"))

    def test_req_m2_009_workflow_has_notification_and_scheduler_configuration(self):
        for environment, config in self.configs.items():
            values = config["services"]["m2-room"]["environment"]
            with self.subTest(environment=environment):
                self.assertEqual("http://d-notify:8080/api/d/notify/v1", values.get("D_NOTIFY_BASE_URL"))
                self.assertEqual("9000", values.get("M2_WORKFLOW_POLL_MS"))
                self.assertEqual("45", values.get("M2_LEGACY_TIMEOUT_MINUTES"))

    def test_req_m3_009_identity_service_and_smtp_are_injected(self):
        for environment, config in self.configs.items():
            with self.subTest(environment=environment):
                self.assertEqual("fixture-identity-token",
                                 config["services"]["m3-ticket"]["environment"].get("M3_IDENTITY_SERVICE_TOKEN"))
                values = config["services"]["d-notify"]["environment"]
                for key, expected in (("SMTP_HOST", "fixture.smtp.local"), ("SMTP_PORT", "2525"),
                                      ("SMTP_FROM", "notification@example.test"), ("SMTP_STARTTLS", "false")):
                    self.assertEqual(expected, values.get(key))

    def test_req_p_032_env_init_generates_matching_profiles(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory)
            (target / ".env.example").write_text((ROOT / "infra/compose/.env.example").read_text())
            result = subprocess.run(["make", "-f", str(ROOT / "Makefile"),
                                     "COMPOSE_DIR=" + directory, "env-init"],
                                    cwd=ROOT, capture_output=True, text=True)
            self.assertEqual(0, result.returncode)
            for environment in ("dev", "test", "prod"):
                with self.subTest(environment=environment):
                    values = dict(line.split("=", 1) for line in (target / (".env." + environment)).read_text().splitlines()
                                  if line and not line.startswith("#") and "=" in line)
                    self.assertEqual(environment, values["POSTGRES_DB_SUFFIX"])
                    self.assertEqual(environment, values["SPRING_PROFILES_ACTIVE"])

    def test_req_p_032_env_init_never_overwrites_existing_environment(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory)
            (target / ".env.example").write_text((ROOT / "infra/compose/.env.example").read_text())
            existing = target / ".env.test"
            existing.write_text("POSTGRES_DB_SUFFIX=test\nSPRING_PROFILES_ACTIVE=custom-test\n")
            before = existing.read_bytes()
            result = subprocess.run(["make", "-f", str(ROOT / "Makefile"),
                                     "COMPOSE_DIR=" + directory, "env-init"],
                                    cwd=ROOT, capture_output=True, text=True)
            self.assertEqual(0, result.returncode)
            self.assertEqual(before, existing.read_bytes())

    def test_req_p_032_project_network_volume_and_port_names_are_disjoint(self):
        seen_ports, seen_volumes, seen_networks = set(), set(), set()
        for prefix, (environment, config) in enumerate(self.configs.items(), start=1):
            with self.subTest(environment=environment):
                self.assertEqual("csp-" + environment, config["name"])
                volumes = {item["name"] for item in config.get("volumes", {}).values()}
                networks = {item["name"] for item in config.get("networks", {}).values()}
                self.assertTrue(volumes)
                self.assertTrue(networks)
                self.assertFalse(seen_volumes & volumes)
                self.assertFalse(seen_networks & networks)
                self.assertIn("csp-" + environment + "-pgdata", volumes)
                seen_volumes.update(volumes)
                seen_networks.update(networks)
                ports = [int(port["published"]) for service in config["services"].values()
                         for port in service.get("ports", [])]
                self.assertEqual(8, len(ports))
                self.assertEqual(len(ports), len(set(ports)))
                self.assertTrue(all(port // 10000 == prefix for port in ports))
                self.assertFalse(seen_ports & set(ports))
                seen_ports.update(ports)


if __name__ == "__main__":
    unittest.main()
