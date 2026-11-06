"""REQ-P-026: run the actual scanner on isolated repositories, not a copied regex."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class FakeTestScannerTest(unittest.TestCase):
    def scan(self, methods):
        temporary = tempfile.TemporaryDirectory(prefix="csp-fake-test-")
        fixture = Path(temporary.name).resolve()
        assert fixture.is_relative_to(Path(tempfile.gettempdir()).resolve())
        try:
            scripts = fixture / "scripts"
            scripts.mkdir()
            shutil.copy2(ROOT / "scripts/check-fake-tests.sh", scripts)
            shutil.copytree(ROOT / "scripts/lib", scripts / "lib")
            target = fixture / "services/m1-seat/src/test/java/example/QueryTest.java"
            target.parent.mkdir(parents=True)
            target.write_text("class QueryTest {\n" + methods + "\n}\n", encoding="utf-8")
            subprocess.run(["git", "init", "-q", str(fixture)], check=True, capture_output=True)
            return subprocess.run([os.environ.get("SCANNER_BASH", "bash"), (scripts / "check-fake-tests.sh").as_posix()], cwd=fixture,
                                  capture_output=True, text=True, encoding="utf-8", errors="replace")
        finally:
            temporary.cleanup()

    def test_req_p_026_mockmvc_assertions_are_recognized(self):
        result = self.scan("""
  @Test void req_m1_002_ok() {
    mvc.perform(get("/seats")).andExpect(status().isOk());
  }
  @Test void req_m1_002_bad() {
    mvc.perform(get("/seats?floor=0")).andExpect(status().isBadRequest());
  }
""")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("[PASS] PT-02", result.stdout)

    def test_req_p_026_empty_test_is_still_rejected(self):
        result = self.scan("""
  @Test void req_m1_002_empty() {}
  @Test void req_m1_002_other() {
    mvc.perform(get("/seats")).andExpect(status().isOk());
  }
""")
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("[FAIL] PT-02", result.stdout)

    def test_req_p_026_pt08_ignores_lifecycle_helpers(self):
        """PT-08 只应检查 @Test 方法，不应把 @BeforeEach 等辅助方法当成测试。

        实测旧实现把所有 `void xxx(` 都算作测试方法，在本仓库误报 59 处，
        导致 `STRICT=1`（make verify-strict，发布前门禁）永远失败。
        """
        result = self.scan("""
  @Test
  void req_m1_002_ok() {
    assertThat(1).isEqualTo(1);
  }

  @BeforeEach
  void setUp() { }

  @AfterAll
  static void resetState() { }

  @DynamicPropertySource
  static void properties(Registry r) { }
""")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("[PASS] PT-08", result.stdout)

    def test_req_p_026_pt08_still_flags_unnamed_test_methods(self):
        """收紧 PT-08 后仍必须能抓到真正缺 req_ 前缀的 @Test。"""
        result = self.scan("""
  @Test
  void shouldBeCaught() {
    assertThat(1).isEqualTo(1);
  }
""")
        self.assertNotEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("[WARN] PT-08", result.stdout)

    def test_req_p_026_existing_assertj_is_recognized(self):
        result = self.scan("""
  @Test void req_m1_002_projection() {
    assertThat(service.search(criteria)).containsExactly(expectedSeat);
  }
""")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("[PASS] PT-02", result.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
