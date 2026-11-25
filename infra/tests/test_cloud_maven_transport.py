"""REQ-P-014: real Maven native HTTP header wait is bounded; no public download."""
import http.server
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]


class MavenTransportTest(unittest.TestCase):
    def test_req_p_014_native_socket_header_wait_fails_with_read_timeout(self):
        shell = ROOT / "infra/docker/maven-build.sh"
        self.assertTrue(shell.is_file(), "Maven bounded build implementation missing")
        home = os.getenv("CLOUD_MAVEN_TEST_HOME", "")
        self.assertTrue((Path(home) / "bin/mvn").is_file(), "CLOUD_MAVEN_TEST_HOME_REQUIRED")
        accepted = threading.Event()
        release = threading.Event()
        class Stalled(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                accepted.set()
                release.wait(20)
            def log_message(self, *args):
                pass
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Stalled)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with tempfile.TemporaryDirectory() as folder:
                private = Path(folder)
                settings = private / "settings.xml"
                settings.write_text("<settings><mirrors><mirror><id>fixture</id><mirrorOf>*</mirrorOf>"
                                    "<url>http://127.0.0.1:" + str(server.server_port) +
                                    "</url></mirror></mirrors></settings>")
                (private / "pom.xml").write_text("<project><modelVersion>4.0.0</modelVersion><parent>"
                    "<groupId>org.csp.fixture</groupId><artifactId>parent</artifactId><version>1</version>"
                    "<relativePath/></parent><artifactId>child</artifactId></project>")
                child = dict(os.environ, PATH=home + "/bin:" + os.environ["PATH"],
                             MAVEN_HOME=home, CSP_MAVEN_SETTINGS_PATH=str(settings),
                             CSP_MAVEN_CONNECT_TIMEOUT_MS="1000", CSP_MAVEN_READ_TIMEOUT_MS="1000",
                             CSP_MAVEN_PHASE_TIMEOUT_SECONDS="60", CSP_MAVEN_CACHE_PATH=str(private / "repo"))
                child.pop("MAVEN_ARGS", None)
                child.pop("MAVEN_OPTS", None)
                start = time.monotonic()
                result = subprocess.run(["bash", str(shell), "go-offline"], cwd=private,
                                        env=child, capture_output=True, text=True, timeout=15)
                self.assertTrue(accepted.is_set(), "Maven did not reach stalled HTTP fixture")
                self.assertNotEqual(0, result.returncode)
                self.assertLess(time.monotonic() - start, 12)
                self.assertIn("Read timed out", result.stdout + result.stderr)
        finally:
            release.set()
            server.shutdown()
            server.server_close()
            thread.join(3)


if __name__ == "__main__":
    unittest.main()
