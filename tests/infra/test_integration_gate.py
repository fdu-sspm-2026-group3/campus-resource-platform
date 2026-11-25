"""REQ-X-013: the Maven lifecycle must execute real *IT classes."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
N = {"m": "http://maven.apache.org/POM/4.0.0"}


class IntegrationGateTest(unittest.TestCase):
    def test_req_x_013_failsafe_is_active_and_packages_provider_before_consumer(self):
        parent = ET.parse(ROOT / "pom.xml")
        active = parent.findall("m:build/m:plugins/m:plugin/m:artifactId", N)
        self.assertIn("maven-failsafe-plugin", [item.text for item in active])
        modules = [item.text for item in parent.findall("m:modules/m:module", N)]
        self.assertLess(modules.index("services/d-space"), modules.index("services/m1-seat"))
        source = (ROOT / "services/m1-seat/src/test/java/com/fudan/csp/m1seat/SpaceConsumerFixture.java").read_text()
        self.assertIn("services/d-space/target/d-space-0.1.0-SNAPSHOT.jar", source)


if __name__ == "__main__":
    unittest.main()
