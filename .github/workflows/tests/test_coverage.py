from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from xml.etree import ElementTree

from sarga_ci.build.coverage import CombinedCoverage


class CombinedCoverageTest(unittest.TestCase):
    def setUp(self) -> None:
        sandbox = TemporaryDirectory()
        self.addCleanup(sandbox.cleanup)
        self.root = Path(sandbox.name)
        self.coverage = CombinedCoverage(self.root)

    def write_report(self, module: str, counters: dict[str, tuple[int, int]]) -> None:
        build = self.root / module / "build"
        inventory = build / "coverage-inputs" / "module.tsv"
        inventory.parent.mkdir(parents=True)
        inventory.write_text(f"module\t{module}\ntest\ttrue\nintegrationTest\ttrue\nExample.class\taabb\n")
        report = ElementTree.Element("report", {"name": module})
        for kind, (covered, missed) in counters.items():
            ElementTree.SubElement(report, "counter", type=kind, covered=str(covered), missed=str(missed))
        output = build / "reports" / "jacoco" / "jacocoCombinedReport" / "jacocoCombinedReport.xml"
        output.parent.mkdir(parents=True)
        ElementTree.ElementTree(report).write(output, encoding="utf-8")

    def test_exact_minimum_and_full_coverage_both_pass(self) -> None:
        names = ("LINE", "BRANCH", "INSTRUCTION", "COMPLEXITY", "METHOD", "CLASS")
        self.write_report("at-minimum", dict.fromkeys(names, (9, 1)))
        self.write_report("fully-covered", dict.fromkeys(names, (10, 0)))
        self.coverage.verify()

    def test_every_metric_passes_independently_per_module(self) -> None:
        counters = dict.fromkeys(("LINE", "BRANCH", "INSTRUCTION", "COMPLEXITY", "METHOD", "CLASS"), (100, 0))
        self.write_report("covered", counters)
        self.write_report("under-minimum", counters | {"BRANCH": (8999, 1001), "METHOD": (0, 10)})
        with self.assertRaisesRegex(ValueError, r"90%.*under-minimum \(branch, method\)"):
            self.coverage.verify()

    def test_module_without_branches_is_supported(self) -> None:
        names = ("LINE", "INSTRUCTION", "COMPLEXITY", "METHOD", "CLASS")
        self.write_report("straight-line", dict.fromkeys(names, (10, 0)))
        self.coverage.verify()

    def test_missing_line_evidence_cannot_pass(self) -> None:
        names = ("BRANCH", "INSTRUCTION", "COMPLEXITY", "METHOD", "CLASS")
        self.write_report("missing-lines", dict.fromkeys(names, (10, 0)))
        with self.assertRaisesRegex(ValueError, "missing line coverage counter"):
            self.coverage.verify()
