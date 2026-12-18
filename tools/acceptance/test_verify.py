import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from xml.etree import ElementTree as ET
from zipfile import ZipFile

from verify import application_jar, check_reports, required_cases


class AcceptanceChecks(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.path = self.folder / "TEST-replay.Customer.xml"
        self.cases = ["replay.Customer\tfuel", "replay.Customer\ttiming"]
        self.suite = ET.Element("testsuite", name="replay.Customer", tests="2",
                                failures="0", skipped="0", errors="0")
        for test in ("fuel()", "timing()"):
            ET.SubElement(self.suite, "testcase", name=test, classname="replay.Customer")

    def check(self):
        ET.ElementTree(self.suite).write(self.path)
        check_reports(self.folder, self.cases)

    def test_named_passes(self):
        self.check()

    def test_unrelated_passes_cannot_replace_a_required_test(self):
        for replacement in ("extra()", "fuel()"):
            with self.subTest(replacement=replacement), self.assertRaises(ValueError):
                self.suite[1].set("name", replacement)
                self.check()

    def test_skip_or_failure_even_when_totals_claim_success(self):
        for tag in ("skipped", "failure", "error"):
            item = ET.SubElement(self.suite[1], tag)
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                self.check()
            self.suite[1].remove(item)

    def test_previous_green_run_cannot_qualify_this_one(self):
        self.check()
        os.utime(self.path, (1, 1))
        marker = self.folder / "start"
        marker.touch()
        with self.assertRaisesRegex(ValueError, "Stale report"):
            check_reports(self.folder, self.cases, marker)

    def test_missing_file_and_incomplete_suite(self):
        with self.assertRaises(FileNotFoundError):
            check_reports(self.folder, self.cases)
        self.suite.set("tests", "3")
        with self.assertRaises(ValueError):
            self.check()

    def test_only_windows_requires_both_lock_cases(self):
        windows = set(required_cases(True))
        portable = set(required_cases(False))
        self.assertEqual(windows - portable, {
            "data.project.draft.DraftsTest\tfinish removes draft while a reader holds the draft BIN",
            "data.project.draft.DraftsTest\tfinish removes draft while a reader holds draft json",
        })
        self.assertEqual(7, sum("CalibrationStrategyReplayTest" in case for case in portable))
        self.assertIn("replay.Med17FullWorkflowReplayTest\tdazaDs1FullSession", portable)

    def test_upgrade_cannot_pass_with_baseline_still_installed(self):
        jar = self.folder / "app/MxT-example.jar"
        jar.parent.mkdir()
        with ZipFile(jar, "w") as out:
            out.writestr("version.txt", "1.0.0")
        self.assertEqual(jar, application_jar(self.folder, Path("MxT-1.0.0.msi")))
        with self.assertRaises(ValueError):
            application_jar(self.folder, Path("MxT-2.1.7-beta.311.msi"))
