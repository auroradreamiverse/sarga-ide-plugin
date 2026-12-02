from dataclasses import dataclass
from pathlib import Path
import shutil
from xml.etree import ElementTree


@dataclass(frozen=True)
class ModuleCoverage:
    directory: Path
    record: bytes
    suite_sources: dict[str, bool]
    classes: int

    @classmethod
    def load(cls, root: Path, manifest: Path) -> "ModuleCoverage":
        entries = manifest.read_text(encoding="utf-8").splitlines()
        relative = manifest.relative_to(root).parents[2]
        if len(entries) < 3 or entries[0] != f"module\t{relative.as_posix()}":
            raise ValueError(f"{manifest}: coverage module path does not match the recorded owner")
        suites = {}
        for expected, line in zip(("test", "integrationTest"), entries[1:3], strict=True):
            name, present = line.split("\t")
            if name != expected or present not in ("true", "false"):
                raise ValueError(f"{manifest}: invalid coverage suite declaration")
            suites[name] = present == "true"
        return cls(relative, manifest.read_bytes(), suites, len(entries) - 3)

    def verify_suite(self, artifact: Path, suite: str) -> Path | None:
        build = artifact / self.directory / "build"
        archived = build / "coverage-inputs" / "module.tsv"
        if not archived.is_file():
            raise ValueError(f"{self.directory}: {suite} has no compiled class inventory")
        if archived.read_bytes() != self.record:
            raise ValueError(f"{self.directory}: {suite} used different production classes or test inputs")
        if not self.suite_sources[suite]:
            return None

        results = sorted((build / "test-results" / suite).glob("TEST-*.xml"))
        executed = 0
        for report in results:
            cases = ElementTree.parse(report).getroot().iter("testcase")
            for case in cases:
                if case.find("failure") is not None or case.find("error") is not None:
                    raise ValueError(f"{self.directory}: {suite} reported a failing test in {report.name}")
                executed += case.find("skipped") is None
        if not executed:
            raise ValueError(f"{self.directory}: {suite} has no executed tests")
        execution = build / "jacoco" / f"{suite}.exec"
        if not execution.is_file() or execution.stat().st_size == 0:
            raise ValueError(f"{self.directory}: {suite} has no JaCoCo execution data")
        return execution

    def coverage_counts(self, implementation: Path) -> tuple[tuple[int, int], tuple[int, int]]:
        xml = implementation / self.directory / "build/reports/jacoco/jacocoCombinedReport/jacocoCombinedReport.xml"
        if not xml.is_file():
            raise ValueError(f"{self.directory}: missing combined coverage report")
        report = ElementTree.parse(xml).getroot()

        def counter(kind: str) -> tuple[int, int]:
            found = report.find(f"counter[@type='{kind}']")
            return (int(found.attrib["covered"]), int(found.attrib["missed"])) if found is not None else (0, 0)

        return counter("LINE"), counter("BRANCH")


@dataclass(frozen=True)
class CombinedCoverage:
    implementation: Path

    def prepare(self, unit: Path, integration: Path) -> None:
        for module in self.modules():
            if module.classes and not any(module.suite_sources.values()):
                raise ValueError(f"{module.directory}: owned JVM classes have no test sources")
            data = self.implementation / module.directory / "build/jacoco"
            sources = {
                "test": module.verify_suite(unit, "test"),
                "integrationTest": module.verify_suite(integration, "integrationTest"),
            }
            data.mkdir(parents=True, exist_ok=True)
            for name, source in sources.items():
                target = data / f"{name}.exec"
                if source is not None:
                    shutil.copyfile(source, target)
                else:
                    target.unlink(missing_ok=True)

    def verify(self) -> None:
        failed = []
        for module in self.modules():
            if not module.classes:
                continue
            lines, branches = module.coverage_counts(self.implementation)
            print(f"{module.directory}\tlines {lines[0]}/{sum(lines)}\tbranches {branches[0]}/{sum(branches)}")
            if lines[1] or branches[1] or sum(lines) == 0:
                failed.append(module.directory.as_posix())
        if failed:
            raise ValueError(f"100% line and branch coverage required: {', '.join(failed)}")

    def modules(self) -> list[ModuleCoverage]:
        inventory = sorted(self.implementation.glob("**/build/coverage-inputs/module.tsv"))
        if not inventory:
            raise ValueError("No JVM module coverage inventories were produced")
        return [ModuleCoverage.load(self.implementation, manifest) for manifest in inventory]
