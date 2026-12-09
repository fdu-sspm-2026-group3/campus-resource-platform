"""REQ-P-026：验证抽样工具的环境准备与失败证据。"""
import contextlib
import importlib
import io
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tests/quality"))
runner = importlib.import_module("run_pit")
preparer = importlib.import_module("prepare_pit")


class PitRunnerTest(unittest.TestCase):
    def test_req_p_026_cold_cache_resolves_tool_dependencies_outside_home(self):
        with tempfile.TemporaryDirectory() as temp:
            evidence = Path(temp)
            commands = []
            resolved = []

            def execute(command, **kwargs):
                commands.append(command)
                if "dependency:build-classpath" in command:
                    output = Path(next(arg.split("=", 1)[1] for arg in command
                                       if arg.startswith("-Dmdep.outputFile=")))
                    if "-f" in command:
                        pom = Path(command[command.index("-f") + 1])
                        document = ET.parse(pom)
                        for dependency in document.findall(".//" + preparer.tag("dependency")):
                            artifact = dependency.findtext(preparer.tag("artifactId"))
                            version = dependency.findtext(preparer.tag("version"))
                            resolved.append((artifact, version))
                        output.write_text(os.pathsep.join(str(evidence / (name + ".jar"))
                                                         for name, _ in resolved))
                    else:
                        output.write_text(str(evidence / "service-dependencies.jar"))
                return subprocess.CompletedProcess(command, 0)

            with patch.object(preparer.subprocess, "run", side_effect=execute):
                preparer.prepare(ROOT, "m3-ticket", evidence, ["mvn"])
            self.assertEqual(set(resolved), {("pitest", "1.15.3"),
                                             ("pitest-junit5-plugin", "1.2.1"),
                                             ("junit-platform-launcher", "1.10.2")})
            javac = next(command for command in commands if command[0] == "javac")
            classpath = javac[javac.index("-cp") + 1]
            self.assertIn(str(evidence / "service-dependencies.jar"), classpath)
            self.assertIn(str(evidence / "pitest.jar"), classpath)
            self.assertNotIn(str(Path.home() / ".m2"), classpath)

    def test_req_p_026_prepare_timeout_stops_before_mutation_and_keeps_summary(self):
        with tempfile.TemporaryDirectory() as temp:
            evidence = Path(temp) / "evidence"
            env = {"PIT_STAGE": "m3", "PIT_EVIDENCE": str(evidence),
                   "PIT_PREPARE_BUDGET_SECONDS": "60"}
            with patch.dict(os.environ, env), patch.object(sys, "argv", ["run", "--mvn", "mvn"]), \
                    patch.object(runner.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)), \
                    patch.object(runner.subprocess, "check_output", side_effect=["abc123\n", ""]), \
                    patch.object(runner.subprocess, "Popen") as process, \
                    patch.object(runner.os, "killpg") as kill_group, \
                    contextlib.redirect_stdout(io.StringIO()):
                process.return_value.pid = 12345
                process.return_value.wait.side_effect = [subprocess.TimeoutExpired("prepare", 60), 0]
                code = runner.main()
            self.assertEqual(code, 1)
            self.assertEqual(process.call_count, 1)
            kill_group.assert_any_call(12345, signal.SIGTERM)
            summary = json.loads((evidence / "summary.json").read_text())
            self.assertEqual(summary["status"], "FAILED")
            self.assertIn("PIT_PREPARATION_TIMEOUT", summary["reasons"])
            self.assertTrue((evidence / "prepare.log").exists())

    def test_req_p_026_temp_directory_follows_linux_environment_in_both_jvms(self):
        with tempfile.TemporaryDirectory() as temp:
            evidence = Path(temp) / "evidence"
            env = {"PIT_STAGE": "m3", "PIT_EVIDENCE": str(evidence), "TMPDIR": temp}
            with patch.dict(os.environ, env), patch.object(sys, "argv", ["run", "--mvn", "mvn"]), \
                    patch.object(runner.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)), \
                    patch.object(runner.subprocess, "check_output", side_effect=["abc123\n", ""]), \
                    patch.object(runner.subprocess, "Popen") as process, \
                    patch.object(runner.os, "killpg"), \
                    contextlib.redirect_stdout(io.StringIO()):
                process.return_value.wait.side_effect = [0, 1]
                runner.main()
            command = process.call_args_list[-1].args[0]
            jvm_arg = next(arg for arg in command if arg.startswith("-DjvmArgs="))
            self.assertIn("-Djava.io.tmpdir=" + str(Path(temp).resolve()), jvm_arg)
            self.assertIn("-Djunit.jupiter.tempdir.basedir=" + str(Path(temp).resolve()), command)
            self.assertNotIn("/private/tmp", " ".join(command))

    def test_req_p_026_writer_followup_preserves_original_tests_and_boundary_cases(self):
        base = runner.STAGES["m2-writer"]
        followup = runner.STAGES["m2-writer-followup"]
        self.assertEqual(followup[:2], base[:2])
        self.assertTrue(set(base[2]).issubset(followup[2]))
        self.assertIn("m2room.api.ApprovalWriterBoundaryTest", followup[2])

    def test_req_p_026_parent_exit_does_not_leave_a_worker_running(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            marker = folder / "worker-still-running"
            pid_file = folder / "worker.pid"
            worker = ("import pathlib,signal,time; "
                      "signal.signal(signal.SIGTERM, signal.SIG_IGN); time.sleep(0.7); "
                      f"pathlib.Path({str(marker)!r}).write_text('alive'); time.sleep(10)")
            parent = ("import pathlib,subprocess,sys,time; "
                      f"child=subprocess.Popen([sys.executable,'-c',{worker!r}]); "
                      f"pathlib.Path({str(pid_file)!r}).write_text(str(child.pid)); time.sleep(0.1)")
            try:
                code = runner.run_bounded([sys.executable, "-c", parent], ROOT, folder / "run.log", 30)
                self.assertEqual(code, 0)
                self.assertTrue(pid_file.exists())
                time.sleep(0.9)
                self.assertFalse(marker.exists(), "退出后的子进程仍在执行")
            finally:
                if pid_file.exists():
                    try:
                        os.kill(int(pid_file.read_text()), signal.SIGKILL)
                    except ProcessLookupError:
                        pass


if __name__ == "__main__":
    unittest.main()
