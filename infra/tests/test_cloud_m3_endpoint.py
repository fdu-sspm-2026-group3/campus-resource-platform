"""REQ-P-014: actual Compose interpolation and private cloud.env endpoint reading."""
import contextlib
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
import cloud_config
from test_cloud_compose import model

DEFAULT = "http://m1-seat:8080/api/m1/v1"


class CloudM3EndpointTest(unittest.TestCase):
    def test_req_p_014_real_compose_default_and_empty_are_shared_by_m2_m3(self):
        for value in (None, ""):
            child = {key: value for key, value in os.environ.items() if key != "M1_BASE_URL"}
            with patch.dict(os.environ, child, clear=True):
                config = model("test", **({} if value is None else {"M1_BASE_URL": value}))
            for name in ("m2-room", "m3-ticket"):
                self.assertEqual(DEFAULT, config["services"][name]["environment"].get("M1_BASE_URL"), name)

    def test_req_p_014_real_compose_explicit_service_loopback_bridge_https_values(self):
        for value in (DEFAULT, "http://127.0.0.1:28081/api/m1/v1",
                      "http://172.28.4.1:28991/api/m1/v1", "https://m1.example.test/api/m1/v1"):
            with self.subTest(value=value):
                config = model("test", M1_BASE_URL=value)
                for name in ("m2-room", "m3-ticket"):
                    self.assertEqual(value, config["services"][name]["environment"].get("M1_BASE_URL"))
                self.assertEqual("127.0.0.1", config["services"]["m1-seat"]["ports"][0]["host_ip"])

    def test_req_p_014_private_cloud_env_reaches_configuration_and_real_compose(self):
        with tempfile.TemporaryDirectory() as folder:
            private = Path(folder) / "test"
            private.mkdir(mode=0o700)
            envfile, tokenfile = private / "cloud.env", private / "tokens.env"
            endpoint = "http://172.28.4.1:28991/api/m1/v1"
            envfile.write_text("POSTGRES_PASSWORD=fixture-long-password-12345678\n"
                               "CLOUD_TRUSTED_REGISTRIES=registry.example\n"
                               + "".join(name + "=registry.example/" + name.lower() + ":fixed\n" for name in (
                                   "POSTGRES_IMAGE", "MAVEN_IMAGE", "JRE_IMAGE", "NODE_IMAGE", "NGINX_IMAGE"))
                               + "M1_BASE_URL=" + endpoint + "\n")
            tokenfile.write_text("")
            envfile.chmod(0o600)
            tokenfile.chmod(0o600)
            observed = io.StringIO()
            child = {key: value for key, value in os.environ.items()
                     if key not in ("CLOUD_OFFLINE_ENV_FILE", "CLOUD_OFFLINE_TEST", "M1_BASE_URL")}
            child.update(CLOUD_ENV_FILE=str(envfile), CLOUD_TOKEN_ENV_FILE=str(tokenfile))
            with patch.dict(os.environ, child, clear=True), contextlib.redirect_stdout(observed), \
                    patch.object(cloud_config, "key_directories", return_value=(private / "rsa", private / "receipts")):
                values = cloud_config.env_values(cloud_config.secret_file(envfile))
                cloud_config.values_checked(values)
                exported, files, returned = cloud_config.configuration("test")
                self.assertEqual(endpoint, exported["M1_BASE_URL"])
                config = cloud_config.render("test", exported, files, returned)
            for name in ("m2-room", "m3-ticket"):
                self.assertEqual(endpoint, config["services"][name]["environment"]["M1_BASE_URL"])
            self.assertEqual("", observed.getvalue(), "private env values must not be echoed")
            envfile.chmod(0o644)
            with self.assertRaisesRegex(Exception, "UNSAFE_CLOUD_SECRET_FILE"):
                cloud_config.secret_file(envfile)

    def test_req_p_014_endpoint_accepts_only_structured_existing_service_or_secure_transport(self):
        for value in ("", DEFAULT, DEFAULT + "/", "http://localhost:28081/api/m1/v1",
                      "http://127.0.0.1:28081/api/m1/v1", "http://[::1]:28081/api/m1/v1",
                      "http://10.0.0.1:28991/api/m1/v1", "http://172.16.0.1:28991/api/m1/v1",
                      "http://192.168.1.1:28991/api/m1/v1", "https://m1.example.test/api/m1/v1"):
            with self.subTest(value=value):
                cloud_config.values_checked({"M1_BASE_URL": value})

    def test_req_p_014_unsafe_endpoint_fails_before_compose_and_does_not_echo_value(self):
        unsafe = ("http://public.example/api/m1/v1", "http://8.8.8.8/api/m1/v1",
                  "http://169.254.169.254/api/m1/v1", "http://0.0.0.0/api/m1/v1",
                  "http://172.32.0.1/api/m1/v1", "http://127.1/api/m1/v1",
                  "https://private-user:private-password@m1.example/api/m1/v1",
                  DEFAULT + "?secret=private-value", DEFAULT + "#private-value",
                  "http://m1-seat:0/api/m1/v1", "http://m1-seat:65536/api/m1/v1",
                  "http://m1-seat:abc/api/m1/v1", "http://m1-seat:/api/m1/v1",
                  "http://m1-seat/api/m1/v2", "file:///api/m1/v1", "http:///api/m1/v1",
                  "http://m1-seat\\@public.example/api/m1/v1", DEFAULT + " ", DEFAULT + "\n",
                  "http://m1-seat/api/m1/v1?", "http://m1-seat/api/m1/v1#")
        for value in unsafe:
            with self.subTest(value=value), self.assertRaisesRegex(Exception, "INVALID_CLOUD_M1_ENDPOINT") as failure:
                cloud_config.values_checked({"M1_BASE_URL": value})
            self.assertNotIn(value, str(failure.exception))


if __name__ == "__main__":
    unittest.main()
