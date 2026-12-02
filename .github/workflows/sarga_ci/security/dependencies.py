from collections import Counter
from dataclasses import dataclass
from hashlib import file_digest
import json
from pathlib import Path

from sarga_ci.security.inventory import DependencyInventory
from sarga_ci.tooling.executable import PinnedExecutable


@dataclass(frozen=True)
class DependencyScan:
    repository: Path

    def run(self) -> None:
        implementation = self.repository / "implementation"
        output = implementation / "build/reports/security/dependencies"
        cache = implementation / "build/trivy-cache"
        bom = output / "resolved.cdx.json"
        report = output / "trivy.json"
        summary = output / "scope.json"
        expected = DependencyInventory(self.repository).write_bom(bom)
        manifest = self.repository / ".github/workflows/tools.toml"
        report.unlink(missing_ok=True)
        summary.unlink(missing_ok=True)
        PinnedExecutable.load(manifest, "trivy").run([
            "sbom", "--scanners", "vuln", "--list-all-pkgs", "--format", "json",
            "--output", str(report), "--cache-dir", str(cache), "--timeout", "8m", "--no-progress", str(bom),
        ], self.repository)

        results = json.loads(report.read_text(encoding="utf-8"))["Results"]
        scanned = {
            package.get("Identifier", {}).get("PURL")
            for result in results for package in result.get("Packages", [])
        }
        missing = expected - scanned
        findings = Counter(
            item["Severity"].upper()
            for result in results for item in (result.get("Vulnerabilities") or [])
        )
        with bom.open("rb") as stream:
            digest = file_digest(stream, "sha256").hexdigest()
        database = json.loads((cache / "db/metadata.json").read_text(encoding="utf-8"))
        summary.write_text(json.dumps({
            "sbomSha256": digest,
            "vulnerabilityDatabase": database,
            "expectedPackages": len(expected),
            "scannedPackages": len(expected & scanned),
            "unscannedPackages": sorted(missing),
            "findings": dict(sorted(findings.items())),
        }, indent=2) + "\n", encoding="utf-8")

        if missing:
            raise ValueError(f"Trivy did not enumerate {len(missing)} of the resolved components")
        print(f"Trivy enumerated all {len(expected)} resolved components.")
        critical = findings["CRITICAL"]
        high = findings["HIGH"]
        if critical or high:
            raise ValueError(f"Dependency scan found {critical} critical and {high} high findings. Read {report}.")
