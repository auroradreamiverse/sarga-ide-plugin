from base64 import b64decode
from collections import defaultdict
from dataclasses import dataclass
import json
from pathlib import Path
import re
import subprocess
from urllib.parse import quote

from sarga_ci.build.coverage import CombinedCoverage


@dataclass(frozen=True, order=True)
class Component:
    ecosystem: str
    namespace: str
    name: str
    version: str

    def purl(self) -> str:
        namespace = f"{quote(self.namespace, safe='')}/" if self.namespace else ""
        return f"pkg:{self.ecosystem}/{namespace}{quote(self.name, safe='')}@{quote(self.version, safe='')}"

    def json(self, uses: set[str]) -> dict:
        return {
            "type": "library",
            "bom-ref": self.purl(),
            **({"group": self.namespace} if self.namespace else {}),
            "name": self.name,
            "version": self.version,
            "purl": self.purl(),
            "properties": [{"name": "sarga:scope", "value": use} for use in sorted(uses)],
        }


@dataclass(frozen=True)
class DependencyInventory:
    repository: Path

    @property
    def implementation(self) -> Path:
        return self.repository / "implementation"

    @property
    def modules(self) -> list[Path]:
        return [item.directory for item in CombinedCoverage(self.implementation).modules() if item.classes]

    @property
    def node_locks(self) -> tuple[Path, ...]:
        return (
            self.repository / ".github/workflows/commitlint/package-lock.json",
            self.implementation / "sarga-ide-plugin/adapter/vscode/package-lock.json",
        )

    def gradle_components(self) -> dict[Component, set[str]]:
        inventory = defaultdict(set)
        for directory in [*self.modules, Path("build-logic")]:
            report = self.implementation / directory / "build/security-inputs"
            active = set((report / "scopes.txt").read_text(encoding="utf-8").splitlines())
            required = (
                {"compileClasspath", "runtimeClasspath", "qualityJars", "spotbugsRuntime", "findsecbugsPlugin"}
                if directory == Path("build-logic") else {
                    "compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath",
                    "integrationTestCompileClasspath", "integrationTestRuntimeClasspath",
                }
            )
            if not required.issubset(active):
                raise ValueError(f"{directory}: missing security dependency scopes {sorted(required - active)}")
            for row in (report / "modules.tsv").read_text(encoding="utf-8").splitlines():
                if not row:
                    continue
                scope, group, name, version = row.split("\t")
                if scope not in active or not all((group, name, version)):
                    raise ValueError(f"{directory}: invalid resolved dependency record")
                inventory[Component("maven", group, name, version)].add(f"{directory.as_posix()}:{scope}")
        return inventory

    def node_components(self) -> dict[Component, set[str]]:
        inventory = defaultdict(set)
        for lock in self.node_locks:
            usage = lock.relative_to(self.repository).as_posix()
            packages = json.loads(lock.read_text(encoding="utf-8"))["packages"]
            for location, item in packages.items():
                if not location:
                    continue
                algorithm, _, encoded = item.get("integrity", "").partition("-")
                digest = b64decode(encoded, validate=True)
                if algorithm != "sha512" or len(digest) != 64 or not item.get("version") or item.get("link"):
                    raise ValueError(f"{usage}: missing npm version or SHA-512 archive integrity for {location}")
                if not item.get("resolved", "").startswith("https://"):
                    raise ValueError(f"{usage}: npm archive origin is not HTTPS for {location}")
                full_name = item.get("name") or location.rsplit("node_modules/", 1)[-1]
                namespace, _, name = full_name.rpartition("/")
                purpose = "development" if item.get("dev") else "runtime"
                inventory[Component("npm", namespace, name, item["version"])].add(f"{usage}:{purpose}")
        return inventory

    def scanner_components(self) -> dict[Component, set[str]]:
        lock = self.repository / ".github/workflows/security/bandit.requirements.lock"
        content = lock.read_text(encoding="utf-8")
        packages = re.findall(r"^([A-Za-z0-9._-]+)==([^\s]+) ", content, flags=re.MULTILINE)
        if not packages:
            raise ValueError("The Python scanner lock is empty")
        return {
            Component("pypi", "", re.sub(r"[-_.]+", "-", name).lower(), version): {"python-sast"}
            for name, version in packages
        }

    def write_bom(self, output: Path) -> set[str]:
        inventory: dict[Component, set[str]] = defaultdict(set)
        for source in (self.gradle_components(), self.node_components(), self.scanner_components()):
            for component, usage in source.items():
                inventory[component].update(usage)
        if not inventory:
            raise ValueError("CycloneDX requires a resolved dependency inventory")
        revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.repository, text=True).strip()
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps({
            "bomFormat": "CycloneDX",
            "specVersion": "1.6",
            "version": 1,
            "metadata": {"component": {"type": "application", "name": "sarga-ide-plugin", "version": revision}},
            "components": [component.json(inventory[component]) for component in sorted(inventory)],
        }, indent=2) + "\n", encoding="utf-8")
        return {component.purl() for component in inventory}
