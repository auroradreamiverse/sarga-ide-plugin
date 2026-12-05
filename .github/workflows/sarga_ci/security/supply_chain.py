from collections import defaultdict
from dataclasses import dataclass
from hashlib import file_digest
import json
from pathlib import Path
import re
import subprocess
import tomllib
from xml.etree import ElementTree

from sarga_ci.build.gradle import GradleWrapper
from sarga_ci.security.inventory import DependencyInventory


@dataclass(frozen=True)
class SupplyChainCheck:
    repository: Path

    def run(self) -> None:
        inventory = DependencyInventory(self.repository)
        GradleWrapper(inventory.implementation).verify()
        gradle = self.check_verification(inventory.implementation)
        locks = [self.check_lock(inventory, directory) for directory in [*inventory.modules, Path("build-logic")]]
        node = inventory.node_components()
        python = inventory.scanner_components()
        actions = self.check_actions()
        tools = self.check_tools()
        output = inventory.implementation / "build/reports/security/supply-chain"
        output.mkdir(parents=True, exist_ok=True)
        revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.repository, text=True).strip()
        (output / "integrity.json").write_text(json.dumps({
            "revision": revision,
            "gradleVerification": gradle,
            "gradleLocks": locks,
            "lockedNpmComponents": len(node),
            "lockedPythonComponents": len(python),
            "externalActions": actions,
            "toolPins": tools,
        }, indent=2) + "\n", encoding="utf-8")
        print(f"Verified strict artifact checksums and {len(locks)} Gradle lockfiles.")

    def check_verification(self, implementation: Path) -> dict:
        path = implementation / "gradle/verification-metadata.xml"
        document = ElementTree.parse(path).getroot()
        namespace = {"g": "https://schema.gradle.org/dependency-verification"}
        configuration = document.find("g:configuration", namespace)
        if configuration is None or configuration.findtext("g:verify-metadata", namespaces=namespace) != "true":
            raise ValueError("Gradle dependency verification must cover artifact metadata")
        if configuration.find("g:trusted-artifacts", namespace) is not None:
            raise ValueError("Gradle artifacts require precise verification entries")

        artifacts = document.findall("g:components/g:component/g:artifact", namespace)
        if not artifacts:
            raise ValueError("Gradle verification metadata has no pinned artifacts")
        for artifact in artifacts:
            hashes = artifact.findall("g:sha256", namespace)
            if not hashes or any(not re.fullmatch(r"[a-f0-9]{64}", digest.get("value", "")) for digest in hashes):
                raise ValueError(f"Gradle verification is missing SHA-256 for {artifact.get('name')}")
        with path.open("rb") as stream:
            return {"artifacts": len(artifacts), "sha256": file_digest(stream, "sha256").hexdigest()}

    def check_lock(self, inventory: DependencyInventory, relative: Path) -> dict:
        directory = inventory.implementation / relative
        path = directory / "gradle.lockfile"
        active = set((directory / "build/security-inputs/scopes.txt").read_text(encoding="utf-8").splitlines())
        locked = defaultdict(set)
        for line in path.read_text(encoding="utf-8").splitlines():
            if line and not line.startswith("#"):
                coordinate, scopes = line.split("=", 1)
                if coordinate != "empty" and (coordinate.count(":") != 2 or not scopes):
                    raise ValueError(f"{relative}: invalid Gradle dependency lock")
                for scope in scopes.split(","):
                    if scope:
                        locked[scope].add(coordinate)
        missing = active - locked.keys()
        if missing:
            raise ValueError(f"{relative}: Gradle configurations missing locks: {', '.join(sorted(missing))}")
        for row in (directory / "build/security-inputs/modules.tsv").read_text(encoding="utf-8").splitlines():
            if row:
                scope, *fields = row.split("\t")
                coordinate = ":".join(fields)
                if coordinate not in locked[scope]:
                    raise ValueError(f"{relative}: {scope} resolved unlocked dependency {coordinate}")
        with path.open("rb") as stream:
            return {"module": relative.as_posix(), "scopes": sorted(active), "sha256": file_digest(stream, "sha256").hexdigest()}

    def check_actions(self) -> int:
        external = set()
        for workflow in (self.repository / ".github/workflows").glob("*.yml"):
            content = workflow.read_text(encoding="utf-8")
            for action in re.findall(r"^\s*(?:-\s*)?uses:\s+([^\s#]+)", content, flags=re.MULTILINE):
                if action.startswith("./.github/workflows/"):
                    if not (self.repository / action).is_file():
                        raise ValueError(f"{workflow.name}: missing reusable workflow {action}")
                    continue
                if not re.fullmatch(r"[A-Za-z0-9_.\-/]+@[a-f0-9]{40}", action):
                    raise ValueError(f"{workflow.name}: unpinned action {action}")
                external.add(action)
        if not external:
            raise ValueError("Expected pinned external workflow actions")
        return len(external)

    def check_tools(self) -> int:
        manifest = self.repository / ".github/workflows/tools.toml"
        with manifest.open("rb") as stream:
            pins = tomllib.load(stream)
        for tool, platforms in pins.items():
            for platform, pin in platforms.items():
                if not pin["url"].startswith("https://") or not re.fullmatch(r"[a-f0-9]{64}", pin["sha256"]):
                    raise ValueError(f"Invalid analyzer archive pin for {tool}/{platform}")
        return sum(len(platforms) for platforms in pins.values())
