"""REQ-P-026: evidence parser must not equate worker failures with killed mutants."""
import importlib.util
from pathlib import Path
import tempfile
import unittest

MODULE = Path(__file__).with_name("pit_report.py")
spec = importlib.util.spec_from_file_location("pit_report", MODULE)
report = importlib.util.module_from_spec(spec)
spec.loader.exec_module(report)
CLASS = "com.fudan.csp.m3ticket.domain.ticket.TicketStateMachine"


def xml(statuses, target=CLASS):
    items = []
    for number, status in enumerate(statuses):
        detected = str(status in ("KILLED", "TIMED_OUT")).lower()
        items.append(f"""<mutation detected="{detected}" status="{status}" numberOfTestsRun="1">
        <sourceFile>TicketStateMachine.java</sourceFile><mutatedClass>{target}</mutatedClass>
        <mutatedMethod>transit</mutatedMethod><methodDescription>()V</methodDescription>
        <lineNumber>{number + 1}</lineNumber><mutator>NEGATE_CONDITIONALS</mutator>
        <indexes><index>{number}</index></indexes><blocks><block>0</block></blocks>
        <killingTest>test</killingTest><description>negated conditional</description></mutation>""")
    return "<mutations>" + "".join(items) + "</mutations>"


class PitReportTest(unittest.TestCase):
    def summarize(self, statuses, **kwargs):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "mutations.xml"
            path.write_text(xml(statuses, kwargs.pop("target", CLASS)))
            return report.summarize(path, [CLASS], **kwargs)

    def test_req_p_026_exact_eighty_percent_is_reported_with_survivor_locations(self):
        result = self.summarize(["KILLED"] * 4 + ["SURVIVED"])
        self.assertEqual(result["status"], "PASSED")
        self.assertEqual(result["killed"], 4)
        self.assertEqual(result["total"], 5)
        self.assertEqual(result["unkilledRate"], 0.2)
        self.assertEqual(result["survivors"][0]["line"], 5)
        self.assertEqual(result["survivors"][0]["class"], CLASS)
        self.assertEqual(result["survivors"][0]["description"], "negated conditional")

    def test_req_p_026_no_coverage_timeout_and_worker_error_do_not_count_as_killed(self):
        result = self.summarize(["KILLED", "NO_COVERAGE", "TIMED_OUT", "RUN_ERROR"])
        self.assertEqual(result["status"], "FAILED")
        self.assertEqual(result["killed"], 1)
        self.assertEqual(result["survived"], 0)
        self.assertEqual(result["unkilledRate"], 0.75)
        self.assertEqual(result["counts"]["NO_COVERAGE"], 1)
        self.assertIn("UNRELIABLE_MUTATION_STATUS", result["reasons"])

    def test_req_p_026_empty_malformed_or_out_of_scope_reports_fail(self):
        for contents in ("<mutations/>", "<bad>", xml(["KILLED"], "unexpected.Class")):
            with self.subTest(contents=contents), tempfile.TemporaryDirectory() as temp:
                path = Path(temp) / "mutations.xml"
                path.write_text(contents)
                with self.assertRaises(ValueError):
                    report.summarize(path, [CLASS])

    def test_req_p_026_expected_class_without_mutations_cannot_silently_disappear(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "mutations.xml"
            path.write_text(xml(["KILLED"]))
            with self.assertRaises(ValueError):
                report.summarize(path, [CLASS, "missing.Class"])

    def test_req_p_026_nonzero_pit_exit_never_reports_pass_even_if_xml_is_green(self):
        result = self.summarize(["KILLED"], process_exit=1)
        self.assertEqual(result["status"], "FAILED")
        self.assertIn("PIT_PROCESS_FAILED", result["reasons"])


if __name__ == "__main__":
    unittest.main()
