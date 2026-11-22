"""REQ-P-025: exercise requirement, test and commit joins through the real script."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]

BASELINE = """# Fixture baseline
| Requirement | Status |
|---|---|
| REQ-M1-001 | 已完成 |
| REQ-M2-002 | 进行中 |
| REQ-M3-003 | 未开始 |
| REQ-D-012 | 未开始 |
| REQ-P-025 | 未开始 |
Duplicate reference: REQ-M1-001.
"""


class TraceabilityTest(unittest.TestCase):
    def scan(self, methods, refs="REQ-M1-001, REQ-M2-002, REQ-M3-003, REQ-D-999"):
        with tempfile.TemporaryDirectory(prefix="csp-traceability-") as directory:
            fixture = Path(directory).resolve()
            scripts = fixture / "scripts"
            scripts.mkdir()
            shutil.copy2(ROOT / "scripts/check-traceability.sh", scripts)
            shutil.copytree(ROOT / "scripts/lib", scripts / "lib")
            docs = fixture / "docs"
            docs.mkdir()
            (docs / "00-需求基线与验收清单.md").write_text(BASELINE, encoding="utf-8")
            target = fixture / "services/d-notify/src/test/java/FixtureTest.java"
            target.parent.mkdir(parents=True)
            target.write_text("class FixtureTest {\n" + methods + "\n}", encoding="utf-8")
            subprocess.run(["git", "init", "-q", str(fixture)], check=True, capture_output=True)
            subprocess.run([
                "git", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                "commit", "--allow-empty", "-qm", "docs(repo): fixture",
                "-m", "Implements: " + refs,
            ], cwd=fixture, check=True, capture_output=True)
            environment = dict(os.environ, STRICT="0")
            return subprocess.run(
                [os.environ.get("SCANNER_BASH", "bash"), str(scripts / "check-traceability.sh")],
                cwd=fixture, env=environment, text=True, encoding="utf-8",
                capture_output=True, check=True,
            ).stdout

    def test_req_p_025_module_ids_and_states_are_counted(self):
        output = self.scan("@Test void req_m1_001_case() {}")
        self.assertIn("需求总数：5", output)
        for prefix in ("M1", "M2", "M3", "D", "P"):
            self.assertRegex(output, rf"REQ-{prefix}-\*\s+1 条")
        self.assertRegex(output, r"\s1\s+已完成")
        self.assertRegex(output, r"\s1\s+进行中")
        self.assertRegex(output, r"\s3\s+未开始")
        self.assertIn("20%（1/5）", output)

    def test_req_p_025_generic_d_and_legacy_aliases_share_known_requirement(self):
        output = self.scan("""
  @Test void req_d_012_current() {}
  @Test void req_dnotify_012_legacy() {}
  @Test void req_dnotify_999_unknown() {}
""")
        self.assertIn("测试中标记的需求：1 条", output)
        self.assertIn("20%（1/5）", output)
        self.assertNotIn("└─ REQ-D-012", output)
        self.assertNotIn("└─ REQ-D-999", output)

    def test_req_p_025_commit_references_include_modules_and_exclude_unknown_ids(self):
        output = self.scan("")
        self.assertIn("[PASS] 提交历史已引用 3 条需求", output)

    def test_req_p_025_unknown_tests_cannot_create_coverage(self):
        output = self.scan("@Test void req_dnotify_999_unknown() {}")
        self.assertIn("测试中标记的需求：0 条", output)
        self.assertIn("尚无任何测试标记需求编号", output)


if __name__ == "__main__":
    unittest.main(verbosity=2)
