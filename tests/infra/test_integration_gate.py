"""REQ-X-013: the Maven lifecycle must execute real *IT classes."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET
import subprocess
import yaml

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

    def test_req_x_013_schema_tests_have_dependencies_and_run_in_required_gate(self):
        result = subprocess.run(["make", "-n", "check"], cwd=ROOT, text=True,
                                capture_output=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("scripts/contracts/check.py diff", result.stdout)
        self.assertIn("tests/contracts", result.stdout)
        jobs = yaml.load((ROOT / ".github/workflows/ci.yml").read_text(),
                         Loader=yaml.BaseLoader)["jobs"]
        for name in ("build", "contract"):
            commands = [step.get("run", "") for step in jobs[name]["steps"]]
            dependency = next((i for i, command in enumerate(commands)
                               if "pip install -r tests/infra/requirements.txt" in command), None)
            self.assertIsNotNone(dependency, name)
            gate = next(i for i, command in enumerate(commands)
                        if ("mvn -B -ntp verify" if name == "build" else "make check-contract") in command)
            self.assertLess(dependency, gate)


if __name__ == "__main__":
    unittest.main()
