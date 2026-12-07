from dataclasses import dataclass
import os
import platform
import re
import shutil
import subprocess
from pathlib import Path
from tarfile import open as open_tar

from sarga_ci.release.catalogue import json_object
from sarga_ci.release.catalogue_source import (
    DISTRIBUTION_REGISTRY, DISTRIBUTION_TYPE, SARGA_REPOSITORY, SargaSource, SargaSourceResolver,
)
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.packages import checksum
from sarga_ci.release.registry import PrivateRegistry
from sarga_ci.release.version import CANDIDATE_VERSION, STABLE_VERSION
from sarga_ci.tooling.executable import PinnedExecutable


OCI_DIGEST = r"sha256:[a-f0-9]{64}"
RELEASE_ROOT = "build/release/publish/"
SOURCE = "org.opencontainers.image.source"
REVISION = "org.opencontainers.image.revision"
VERSION = "org.opencontainers.image.version"
TITLE = "org.opencontainers.image.title"


@dataclass(frozen=True)
class QualificationSdk:
    repository: GitHubRepository
    oras: PinnedExecutable

    @staticmethod
    def paths(directory: Path) -> tuple[Path, Path]:
        if platform.system() == "Darwin":
            home = directory / "Sarga.app/Contents"
            return home, home / "MacOS/Sarga"
        home = directory / "opt/sarga"
        return home, home / "bin/Sarga"

    def install(self, requested: str | None, directory: Path) -> dict:
        if not self.repository.owns_private_container("auroradreamiverse", "sarga"):
            raise ValueError("The Sarga SDK qualification registry must be private")
        stable = None if requested else SargaSourceResolver(self.repository, self.oras).select()
        digest = requested if requested else stable.distribution
        if not re.fullmatch(OCI_DIGEST, digest):
            raise ValueError("Qualification requires a pinned Sarga distribution, or Sarga-SDK-Digest for a candidate")
        directory.mkdir(parents=True, exist_ok=False)
        with PrivateRegistry(self.oras, "auroradreamiverse", self.repository.token).connect() as (run, scratch):
            manifest = scratch / "manifest.json"
            run("manifest", "fetch", "--output", str(manifest), f"{DISTRIBUTION_REGISTRY}@{digest}")
            if f"sha256:{checksum(manifest)}" != digest:
                raise ValueError("The Sarga distribution manifest differs from the selected digest")
            source, version, layer, annotations = self._manifest(json_object(manifest.read_bytes()), digest, bool(requested))
            if stable and source != stable:
                raise ValueError("The stable selection changed")
            archive = scratch / "files.tar.gz"
            run("blob", "fetch", "--output", str(archive), f"{DISTRIBUTION_REGISTRY}@{layer['digest']}")
            if archive.stat().st_size != layer["size"] or f"sha256:{checksum(archive)}" != layer["digest"]:
                raise ValueError("The Sarga distribution payload differs from the OCI layer")
            self._extract(archive, directory, source, version, annotations)
        return {"sourceRevision": source.revision, "distributionDigest": digest, "version": version}

    def _manifest(self, manifest: dict, digest: str, candidate: bool) -> tuple[SargaSource, str, dict, dict]:
        annotations = manifest["annotations"]
        version = annotations[VERSION]
        if (manifest["schemaVersion"] != 2 or manifest["artifactType"] != DISTRIBUTION_TYPE
                or annotations[SOURCE] != f"https://github.com/{SARGA_REPOSITORY}"
                or not re.fullmatch(CANDIDATE_VERSION if candidate else STABLE_VERSION, version)):
            raise ValueError("The selected SDK is not from the required Sarga distribution route")
        layers = [layer for layer in manifest["layers"]
                  if layer.get("annotations", {}).get(TITLE) == "files.tar.gz"]
        if (len(layers) != 1 or layers[0]["mediaType"] != "application/gzip"
                or not re.fullmatch(OCI_DIGEST, layers[0]["digest"])
                or not 1 <= layers[0]["size"] <= 32 * 1024**3):
            raise ValueError("The Sarga distribution must declare one bounded installer layer")
        return SargaSource(annotations[REVISION], digest), version, layers[0], annotations

    def _extract(self, archive: Path, directory: Path, source: SargaSource, version: str, annotations: dict) -> None:
        macos = platform.system() == "Darwin"
        if macos and platform.machine() != "arm64":
            raise ValueError("The Presentation candidate requires a macOS ARM64 runner")
        target, suffix = ("macos-arm64", "pkg") if macos else ("linux-x64", "deb")
        package = f"{target}/sarga-{version}-{target}.{suffix}"
        members = {"release.json", "SHA256SUMS", package}
        extracted = {}
        with open_tar(archive, mode="r|gz") as payload:
            for entry in payload:
                name = entry.name.removeprefix(RELEASE_ROOT)
                if not entry.name.startswith(RELEASE_ROOT) or name not in members:
                    continue
                if name in extracted or not entry.isreg() or entry.size < 1:
                    raise ValueError("The selected Sarga release member is invalid")
                limit = 8 * 1024**3 if name == package else 1024**2
                if entry.size > limit:
                    raise ValueError("A Sarga distribution member exceeds its expected size")
                destination = directory / Path(name).name
                with payload.extractfile(entry) as stream, destination.open("xb") as output:
                    shutil.copyfileobj(stream, output)
                extracted[name] = destination
        if extracted.keys() != members:
            raise ValueError(f"The Sarga distribution did not contain the {target} package and its receipt")
        for name, field in (("release.json", "manifest"), ("SHA256SUMS", "checksums")):
            if checksum(extracted[name]) != annotations[f"aurora.dreamiverse.sarga.release.{field}.sha256"]:
                raise ValueError("Sarga release metadata differs from the OCI manifest")
        metadata = json_object(extracted["release.json"].read_bytes())
        if metadata["sourceRevision"] != source.revision or metadata["version"] != version:
            raise ValueError("Sarga release metadata differs from the pinned SDK identity")
        checksums = extracted["SHA256SUMS"].read_text(encoding="utf-8").splitlines()
        selected = [line.partition("  ")[0] for line in checksums if line.partition("  ")[2] == package]
        if selected != [checksum(extracted[package])]:
            raise ValueError(f"The {target} SDK package does not match the pinned release checksums")
        if macos:
            expanded = directory / "expanded"
            subprocess.run(["/usr/sbin/pkgutil", "--expand-full", str(extracted[package]), str(expanded)], check=True)
            applications = list(expanded.glob("**/Payload/Applications/Sarga.app"))
            if len(applications) != 1:
                raise ValueError("The macOS SDK package requires exactly one Sarga application payload")
            applications[0].rename(directory / "Sarga.app")
            shutil.rmtree(expanded)
        else:
            subprocess.run(["dpkg-deb", "--extract", str(extracted[package]), str(directory)], check=True)
        extracted[package].unlink()
        home, launcher = self.paths(directory)
        if not launcher.is_file() or not os.access(launcher, os.X_OK):
            raise ValueError(f"The selected {target} SDK has no executable launcher")
        if macos:
            receipt = json_object((home / "app/installation.json").read_bytes())
            if receipt["sourceRevision"] != source.revision or receipt["version"] != version:
                raise ValueError("The extracted Sarga application differs from the pinned SDK identity")
        elif not (home / "bin/sarga").exists():
            (home / "bin/sarga").symlink_to("Sarga")
