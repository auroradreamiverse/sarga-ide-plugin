from dataclasses import dataclass
from hashlib import file_digest
import json
from pathlib import Path
import shutil
import subprocess
from zipfile import is_zipfile

from sarga_ci.build.gradle import GradleWrapper
from sarga_ci.commit.message import GitHistory
from sarga_ci.release.catalogue import CatalogueBundle, RESOURCES
from sarga_ci.release.version import StableVersion


RECORD = "editor-packages.json"


def checksum(path: Path) -> str:
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


@dataclass(frozen=True)
class EditorPackageBuild:
    history: GitHistory
    commit: str
    version: str
    catalogue_digest: str = ""
    sarga_source: str = ""

    def build(self, destination: Path, *, offline: bool = False) -> None:
        bundle = self._inputs()
        if destination.exists():
            raise ValueError("Build requires a fresh editor package directory")
        implementation = self.history.repository / "implementation"
        GradleWrapper(implementation).verify()
        arguments = ["./gradlew", "--console=plain", "--no-daemon"]
        if offline:
            arguments.append("--offline")
        subprocess.run(
            [*arguments, f"-PsargaIdeVersion={self.version}",
             ":sarga-ide-plugin:adapter.vscode:packageVsix",
             ":sarga-ide-plugin:adapter.intellij:buildPlugin"],
            cwd=implementation, check=True,
        )
        vscode = implementation / "sarga-ide-plugin/adapter/vscode/build/distributions/sarga-ide-plugin.vsix"
        intellij = implementation / "sarga-ide-plugin/adapter/intellij/build/distributions/adapter.intellij.zip"
        destination.mkdir(parents=True)
        for source, name in zip((vscode, intellij), self._filenames(), strict=True):
            shutil.copyfile(source, destination / name)
        expected = self._receipt(destination, bundle)
        (destination / RECORD).write_text(json.dumps(expected, indent=2) + "\n", encoding="utf-8")

    def verify_receipt(self, directory: Path) -> dict:
        bundle = self._inputs()
        expected = self._receipt(directory, bundle)
        if json.loads((directory / RECORD).read_bytes()) != expected:
            raise ValueError("Editor package receipt differs from the checked source or archive bytes")
        return expected

    def _inputs(self) -> CatalogueBundle:
        StableVersion.parse(self.version)
        if (self.commit != self.history.git("rev-parse", "HEAD")
                or self.history.git("status", "--porcelain", "--untracked-files=no")):
            raise ValueError("Editor packages require a clean checkout of the exact selected commit")
        bundle = CatalogueBundle.load(lambda name: (self.history.repository / RESOURCES / name).read_bytes())
        if self.catalogue_digest and self.catalogue_digest != bundle.content_digest:
            raise ValueError("The package checkout has a different catalogue digest")
        if self.sarga_source and self.sarga_source != bundle.source_revision:
            raise ValueError("The package checkout has a different Sarga source")
        return bundle

    def _filenames(self) -> tuple[str, str]:
        return f"sarga-ide-plugin-{self.version}.vsix", f"sarga-ide-plugin-intellij-{self.version}.zip"

    def _receipt(self, directory: Path, bundle: CatalogueBundle) -> dict:
        entries = {item.name for item in directory.iterdir()}
        if entries - {RECORD} != set(self._filenames()):
            raise ValueError("Expected exactly the VS Code and IntelliJ release archives")
        packages = {}
        for editor, name in zip(("vscode", "intellij"), self._filenames(), strict=True):
            archive = directory / name
            if archive.is_symlink() or not is_zipfile(archive):
                raise ValueError(f"{name} must be a regular editor archive")
            packages[editor] = {"file": name, "bytes": archive.stat().st_size, "sha256": checksum(archive)}
        return {"commit": self.commit, "version": self.version, "catalogueDigest": bundle.content_digest,
                "sargaSource": bundle.source_revision, "packages": packages}
