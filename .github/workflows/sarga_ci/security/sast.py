from dataclasses import dataclass
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
from xml.etree import ElementTree

from sarga_ci.security.inventory import DependencyInventory
from sarga_ci.tooling.executable import PinnedExecutable


@dataclass(frozen=True)
class StaticSecurityScan:
    repository: Path

    @property
    def implementation(self) -> Path:
        return self.repository / "implementation"

    @property
    def output(self) -> Path:
        return self.implementation / "build/reports/security/sast"

    @property
    def tool_manifest(self) -> Path:
        return self.repository / ".github/workflows/tools.toml"

    def run(self) -> None:
        self.output.mkdir(parents=True, exist_ok=True)
        errors = []
        for scan in (self.jvm, self.python, self.shell):
            try:
                scan()
            except (OSError, ValueError, ElementTree.ParseError, subprocess.CalledProcessError) as failure:
                errors.append(str(failure))
        if errors:
            raise ValueError("\n".join(errors))

    def jvm(self) -> None:
        modules = DependencyInventory(self.repository).modules
        classpath = set()
        targets = []
        sources = []
        for relative in modules:
            directory = self.implementation / relative
            record = directory / "build/security-inputs/classpath.txt"
            paths = [Path(path) for path in record.read_text(encoding="utf-8").splitlines() if path]
            missing = [path for path in paths if not path.exists()]
            if missing:
                raise ValueError(f"{relative}: SpotBugs classpath is incomplete")
            classpath.update(str(path) for path in paths)
            compiled = directory / "build/classes/kotlin/main"
            if not compiled.is_dir() or not any(compiled.rglob("*.class")):
                raise ValueError(f"{relative}: SpotBugs needs its compiled production classes")
            targets.append(str(compiled))
            sources.append(str(directory / "src/main/kotlin"))

        staged = self.implementation / "build-logic/build/security-tools"
        plugin, = (staged / "plugins").glob("findsecbugs-plugin-*.jar")
        executable = Path(os.environ["JAVA_HOME"]) / "bin/java"
        report = self.output / "spotbugs.xml"
        report.unlink(missing_ok=True)
        status = self.execute([
            str(executable), "-Xmx2g", "-XX:ActiveProcessorCount=2", "-cp", str(staged / "spotbugs/*"),
            "edu.umd.cs.findbugs.LaunchAppropriateUI", "-textui", "-effort:max", "-low", "-exitcode",
            "-pluginList", str(plugin), "-auxclasspath", os.pathsep.join(sorted(classpath | set(targets))),
            "-sourcepath", os.pathsep.join(sources), f"-xml:withMessages={report}", *targets,
        ], self.output / "spotbugs.log")
        if status not in (0, 1) or not report.is_file():
            raise ValueError(f"SpotBugs did not complete successfully. Read {self.output / 'spotbugs.log'}.")
        data = ElementTree.parse(report).getroot()
        errors = data.find("Errors")
        if errors is not None and (int(errors.get("errors", 0)) or int(errors.get("missingClasses", 0))):
            raise ValueError(f"SpotBugs reported incomplete class analysis. Read {report}.")
        summary = data.find("FindBugsSummary")
        count = int(summary.get("total_classes", 0)) if summary is not None else 0
        if count <= 0:
            raise ValueError("SpotBugs did not analyze any production classes")
        high = [bug.get("type") for bug in data.findall("BugInstance")
                if bug.get("category") == "SECURITY" and bug.get("priority") == "1"]
        (self.output / "jvm-scope.json").write_text(json.dumps({
            "modules": [module.as_posix() for module in modules],
            "classes": count,
            "highSecurityFindings": sorted(high),
        }, indent=2) + "\n", encoding="utf-8")
        print(f"SpotBugs analyzed {count} classes across {len(modules)} modules.")
        if high:
            raise ValueError(f"SpotBugs reported {len(high)} high-priority security findings. Read {report}.")

    def python(self) -> None:
        sources = self.sources(".py")
        report = self.output / "bandit.json"
        report.unlink(missing_ok=True)
        if not sources:
            return

        with TemporaryDirectory(prefix="sarga-ci-bandit-") as directory:
            environment = Path(directory) / "venv"
            subprocess.run([sys.executable, "-m", "venv", str(environment)], check=True)
            python = environment / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
            requirements = self.repository / ".github/workflows/security/bandit.requirements.lock"
            install = self.execute([
                str(python), "-I", "-m", "pip", "install", "--disable-pip-version-check",
                "--require-hashes", "--only-binary=:all:", "--no-deps", "-r", str(requirements),
            ], self.output / "bandit-install.log")
            if install:
                raise ValueError(f"Bandit setup failed. Read {self.output / 'bandit-install.log'}.")
            status = self.execute([
                str(python), "-I", "-m", "bandit", "--ignore-nosec", "--format", "json",
                "--output", str(report), *sources,
            ], self.output / "bandit.log")
        if status not in (0, 1) or not report.is_file():
            raise ValueError(f"Bandit did not complete successfully. Read {self.output / 'bandit.log'}.")
        result = json.loads(report.read_text(encoding="utf-8"))
        analyzed = {Path(filename).as_posix() for filename in result["metrics"]}
        if result.get("errors") or set(sources) - analyzed:
            raise ValueError(f"Bandit did not analyze every Python source. Read {report}.")
        high = [finding for finding in result["results"] if finding["issue_severity"] == "HIGH"]
        print(f"Bandit analyzed {len(sources)} Python sources.")
        if high:
            raise ValueError(f"Bandit reported {len(high)} high-severity findings. Read {report}.")

    def shell(self) -> None:
        sources = self.sources(".sh", ".bash")
        if (self.implementation / "gradlew").is_file():
            sources.append("implementation/gradlew")
        report = self.output / "shellcheck.json"
        if self.sources(".ps1", ".psm1", ".psd1"):
            raise ValueError("PowerShell source requires a pinned PSScriptAnalyzer run")
        with PinnedExecutable.load(self.tool_manifest, "shellcheck").executable() as shellcheck:
            status = self.execute(
                [str(shellcheck), "--norc", "--format=json", *sources], report, combine_output=False,
            )
            if status not in (0, 1):
                raise ValueError(f"ShellCheck did not complete. Read {report}.")
            with PinnedExecutable.load(self.tool_manifest, "actionlint").executable() as actionlint:
                workflows = [str(file) for file in sorted((self.repository / ".github/workflows").glob("*.yml"))]
                status = self.execute(
                    [str(actionlint), "-shellcheck", str(shellcheck), *workflows], self.output / "workflow-shell.log",
                )
        findings = json.loads(report.read_text(encoding="utf-8"))
        if status or any(finding["level"] == "error" for finding in findings):
            raise ValueError("Shell or workflow shell validation failed. Read the SAST reports.")
        print(f"ShellCheck analyzed {len(sources)} shell sources and the workflow commands.")

    def sources(self, *suffixes: str) -> list[str]:
        entries = subprocess.check_output(
            ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=self.repository,
        )
        return sorted({
            os.fsdecode(entry) for entry in entries.split(b"\0")
            if entry and Path(os.fsdecode(entry)).suffix in suffixes and (self.repository / os.fsdecode(entry)).is_file()
        })

    def execute(self, command: list[str], output: Path, *, combine_output: bool = True) -> int:
        with output.open("wb") as stream:
            return subprocess.run(
                command, cwd=self.repository, stdout=stream, stderr=subprocess.STDOUT if combine_output else None,
            ).returncode
