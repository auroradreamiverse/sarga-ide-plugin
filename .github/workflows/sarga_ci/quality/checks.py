from collections import Counter
from dataclasses import asdict, dataclass
import json
from hashlib import sha256
import os
import re
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import tomllib
from xml.etree import ElementTree

from sarga_ci.build.coverage import CombinedCoverage
from sarga_ci.quality.sources import KotlinSources


@dataclass(frozen=True)
class Finding:
    path: str
    line: int
    column: int
    tool: str
    rule: str
    message: str
    source: str

    def fingerprint(self) -> str:
        fields = (self.path, self.tool, self.rule, self.message, self.source)
        return sha256(json.dumps(fields, ensure_ascii=False).encode("utf-8")).hexdigest()


    def counted_measure(self) -> tuple[tuple[str, ...], int] | None:
        if self.tool != "detekt":
            return None
        pattern = {
            "TooManyFunctions": r"with '(\d+)' functions detected",
            "CyclomaticComplexMethod": r"\(complexity: (\d+)\)",
        }.get(self.rule)
        match = re.search(pattern, self.message) if pattern else None
        if not match:
            return None
        start, end = match.span(1)
        message = self.message[:start] + "N" + self.message[end:]
        return (self.path, self.tool, self.rule, message, self.source), int(match.group(1))

@dataclass(frozen=True)
class KotlinQuality:
    repository: Path

    @property
    def implementation(self) -> Path:
        return self.repository / "implementation"

    @property
    def tools(self) -> Path:
        return self.implementation / "build-logic/build/quality-tools"

    @property
    def reports(self) -> Path:
        return self.implementation / "build/reports/quality"

    @property
    def policy(self) -> Path:
        return self.repository / ".github/workflows/quality"

    def run(self) -> None:
        self.reports.mkdir(parents=True, exist_ok=True)
        checks = [self.check_kotlin, self.check_architecture]
        errors = []
        for check in checks:
            try:
                check()
            except (OSError, ValueError, ElementTree.ParseError) as failure:
                errors.append(str(failure))
        if errors:
            raise ValueError("\n".join(errors))

    def adopt(self, revision: str) -> None:
        self.reports.mkdir(parents=True, exist_ok=True)
        with TemporaryDirectory(prefix="sarga-kotlin-adoption-") as temporary:
            baseline = Path(temporary)
            if not KotlinSources(self.repository).baseline(revision, baseline):
                raise ValueError("Kotlin quality needs nonempty adoption sources")
            count = Counter(item.fingerprint() for item in self.analyze(baseline, "baseline"))
        (self.policy / "adoption.json").write_text(json.dumps({
            "commit": revision,
            "policy": self.policy_digest(),
            "findings": dict(sorted(count.items())),
        }, indent=2) + "\n", encoding="utf-8")

    def check_kotlin(self) -> None:
        baseline = json.loads((self.policy / "adoption.json").read_text(encoding="utf-8"))
        if baseline["policy"] != self.policy_digest():
            raise ValueError("Kotlin quality policy differs from the recorded adoption policy")
        revision = baseline["commit"]
        remaining = Counter(baseline["findings"])
        total = remaining.total()
        with TemporaryDirectory(prefix="sarga-kotlin-quality-") as temporary:
            working = Path(temporary)
            if not KotlinSources(self.repository).snapshot(working):
                raise ValueError("Kotlin quality needs nonempty working sources")
            actual = self.analyze(working, "current")

        regressions = []
        for finding in actual:
            key = finding.fingerprint()
            if remaining[key]:
                remaining[key] -= 1
            else:
                regressions.append(finding)

        regressions, reductions = self.verify_reductions(regressions, remaining, revision)
        (self.reports / "kotlin-findings.json").write_text(json.dumps({
            "adoptionCommit": revision,
            "baselineFindings": total,
            "currentFindings": len(actual),
            "regressions": [asdict(finding) for finding in regressions],
            "verifiedReductions": reductions,
        }, indent=2) + "\n", encoding="utf-8")
        print(f"ktlint and Detekt reported {len(actual)} findings, including {len(regressions)} regressions.")
        for finding in regressions:
            print(f"{finding.path}:{finding.line}:{finding.column}: {finding.tool}.{finding.rule}: {finding.message}")
        if regressions:
            raise ValueError(f"Kotlin quality found {len(regressions)} regressions")

    def verify_reductions(
        self, regressions: list[Finding], remaining: Counter, revision: str,
    ) -> tuple[list[Finding], list[dict]]:
        if not any(finding.counted_measure() for finding in regressions):
            return regressions, []
        with TemporaryDirectory(prefix="sarga-kotlin-adopted-measures-") as directory:
            adopted = Path(directory)
            if not KotlinSources(self.repository).baseline(revision, adopted):
                raise ValueError(f"Could not read the pinned Kotlin quality baseline {revision}")
            measured = self.analyze(adopted, "adopted-measures")

        by_owner = {}
        for prior in measured:
            measure = prior.counted_measure()
            fingerprint = prior.fingerprint()
            if measure and remaining[fingerprint]:
                owner, count = measure
                by_owner.setdefault(owner, []).append((count, fingerprint))

        unmatched = []
        reductions = []
        for finding in regressions:
            measure = finding.counted_measure()
            if measure is None:
                unmatched.append(finding)
                continue
            owner, count = measure
            prior = min(
                (entry for entry in by_owner.get(owner, ()) if entry[0] > count and remaining[entry[1]]),
                default=None,
            )
            if prior is None:
                unmatched.append(finding)
            else:
                remaining[prior[1]] -= 1
                reductions.append({"finding": asdict(finding), "adoptedCount": prior[0], "currentCount": count})
        return unmatched, reductions

    def policy_digest(self) -> str:
        with (self.implementation / "gradle/libs.versions.toml").open("rb") as stream:
            versions = tomllib.load(stream)["versions"]
        policy = sha256()
        for source in (self.repository / ".editorconfig", self.policy / "detekt.yml"):
            policy.update(sha256(source.read_bytes()).digest())
        for name in ("kotlin", "ktlint", "detekt"):
            policy.update(f"{name}={versions[name]}\n".encode("utf-8"))
        return policy.hexdigest()

    def analyze(self, root: Path, label: str) -> list[Finding]:
        reports = self.reports / label
        reports.mkdir(parents=True, exist_ok=True)
        with (self.implementation / "gradle/libs.versions.toml").open("rb") as stream:
            language = ".".join(tomllib.load(stream)["versions"]["kotlin"].split(".")[:2])
        inputs = root / "implementation"
        ktlint = reports / "ktlint.xml"
        detekt = reports / "detekt.xml"
        commands = (
            ("ktlint", ktlint, [
                "--relative", f"--reporter=checkstyle,output={ktlint}", "implementation/**/*.kt", "implementation/**/*.kts",
            ], (0, 1)),
            ("detekt", detekt, [
                "--build-upon-default-config", "--config", str(self.policy / "detekt.yml"),
                "--base-path", str(root), "--input", str(inputs), "--fail-on-severity", "Never",
                "--language-version", language, "--report", f"checkstyle:{detekt}",
            ], (0,)),
        )
        findings = []
        for name, report, options, accepted in commands:
            jar, = (self.tools / "analyzers").glob(f"{name}-cli-*-all.jar")
            command = [*self.java(), "-jar", str(jar), *options]
            report.unlink(missing_ok=True)
            if self.execute(command, root, reports / f"{name}.log") not in accepted:
                raise ValueError(f"{name} failed. Read {reports / (name + '.log')}")
            findings.extend(self.read_findings(root, name, report))
        return sorted(findings, key=lambda finding: (finding.path, finding.line, finding.column, finding.rule))

    def read_findings(self, root: Path, tool: str, report: Path) -> list[Finding]:
        findings = []
        for file in ElementTree.parse(report).getroot().findall("file"):
            path = root / file.attrib["name"]
            source = path.read_text(encoding="utf-8").splitlines()
            for item in file.findall("error"):
                attrs = item.attrib
                line = int(attrs.get("line", 1))
                findings.append(Finding(
                    path.relative_to(root).as_posix(), line, int(attrs.get("column", 1)),
                    tool, attrs["source"].rsplit(".", 1)[-1],
                    attrs["message"], source[line - 1].strip() if 1 <= line <= len(source) else "",
                ))
        return findings

    def check_architecture(self) -> None:
        modules = CombinedCoverage(self.implementation).modules()
        manifest = self.reports / "modules.txt"
        manifest.write_text("".join(f"{module.directory.as_posix()}\n" for module in modules if module.classes), encoding="utf-8")
        libraries = self.tools / "architecture"
        classpath = os.pathsep.join((str(libraries), str(libraries / "*")))
        failed = []
        for name in ("konsist", "archunit"):
            report = self.reports / f"{name}.txt"
            report.unlink(missing_ok=True)
            result = self.execute([
                *self.java(), "-cp", classpath, "aurora.dreamiverse.sarga.ide.quality.QualityArchitectureKt",
                name, str(self.implementation), str(manifest), str(report),
            ], self.repository, self.reports / f"{name}.log")
            if report.is_file():
                print(f"{name}: {report.read_text(encoding='utf-8')}", end="")
            if result or not report.is_file():
                failed.append(name)
        if failed:
            raise ValueError(f"Architecture checks failed: {', '.join(failed)}")

    @staticmethod
    def execute(command: list[str], cwd: Path, log: Path) -> int:
        with log.open("wb") as stream:
            return subprocess.run(command, cwd=cwd, stdout=stream, stderr=subprocess.STDOUT).returncode

    @staticmethod
    def java() -> list[str]:
        name = "java.exe" if os.name == "nt" else "java"
        home = os.environ.get("JAVA_HOME")
        executable = str(Path(home) / "bin" / name) if home else name
        return [executable, "-Xmx1g", "-XX:ActiveProcessorCount=2", "-Dfile.encoding=UTF-8"]
