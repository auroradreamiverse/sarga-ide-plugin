from dataclasses import dataclass
from hashlib import file_digest
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
from tarfile import open as open_tar
from zipfile import ZipFile

from sarga_ci.release.catalogue import json_object
from sarga_ci.release.registry import PrivateRegistry


PRESENTATION_REGISTRY = "ghcr.io/auroradreamiverse/sarga-presentation"
PRESENTATION_TYPE = "application/vnd.aurora.sarga.presentation.bundle.v1"
PRESENTATION_HOST = "macos-arm64"
DIGEST = r"sha256:[a-f0-9]{64}"
FINGERPRINT = r"[0-9A-F]{40}|[0-9A-F]{64}"
MANIFEST = "presentation-manifest.json"
PUBLISHER = "presentation-publisher.asc"
BUNDLE_LIMIT = 512 * 1024**2
MACHO_ARM64 = bytes.fromhex("cffaedfe0c000001")


def sha256_file(path: Path) -> str:
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


@dataclass(frozen=True)
class PresentationPackageInput:
    root: Path

    def __post_init__(self) -> None:
        object.__setattr__(self, "root", Path(self.root))

    @property
    def bundle(self) -> Path:
        return self.root / "bundle"

    @property
    def java(self) -> Path:
        return self.root / "java"

    def record(self) -> dict:
        selection = json_object((self.root / "input.json").read_bytes())
        fingerprint = selection["publisherFingerprint"]
        manifest = json_object((self.bundle / MANIFEST).read_bytes())
        if (not re.fullmatch(DIGEST, selection["distributionDigest"])
                or not re.fullmatch(FINGERPRINT, fingerprint)
                or manifest["publisherFingerprint"] != fingerprint
                or set(manifest["hosts"]) != {PRESENTATION_HOST}):
            raise ValueError("Invalid pinned Presentation input for the macOS ARM64 editor packages")
        launcher = self.java / "bin/java"
        with launcher.open("rb") as stream:
            if stream.read(len(MACHO_ARM64)) != MACHO_ARM64:
                raise ValueError("VS Code Presentation requires a macOS ARM64 Java runtime")
        return {"host": PRESENTATION_HOST, "version": manifest["version"],
                "distributionDigest": selection["distributionDigest"],
                "manifestSha256": sha256_file(self.bundle / MANIFEST),
                "publisherFingerprint": fingerprint}

    def gradle_arguments(self) -> list[str]:
        record = self.record()
        return [f"-PsargaPresentationBundleDirectory={self.bundle.resolve()}",
                f"-PsargaPresentationPublisherKey={(self.bundle / PUBLISHER).resolve()}",
                f"-PsargaPresentationPublisherFingerprint={record['publisherFingerprint']}",
                f"-PsargaPresentationJavaHome={self.java.resolve()}"]

    @staticmethod
    def _compare_tree(archive: ZipFile, prefix: str, source: Path) -> set[str]:
        expected = {path.relative_to(source).as_posix(): path for path in source.rglob("*") if path.is_file()}
        actual = {item.filename.removeprefix(prefix): item for item in archive.infolist()
                  if item.filename.startswith(prefix) and not item.is_dir()}
        if not expected or actual.keys() != expected.keys():
            raise ValueError(f"{prefix} differs from the approved Presentation input inventory")
        for name, path in expected.items():
            entry = actual[name]
            if (stat.S_ISLNK(entry.external_attr >> 16) or entry.file_size != path.stat().st_size):
                raise ValueError(f"Unverified Presentation entry: {entry.filename}")
            with archive.open(entry) as stream:
                if file_digest(stream, "sha256").hexdigest() != sha256_file(path):
                    raise ValueError(f"Unverified Presentation entry: {entry.filename}")
        return {entry.filename for entry in actual.values()}

    def verify_archive(self, archive: ZipFile, root: str, *, vscode: bool) -> set[str]:
        record = self.record()
        prefix = f"{root}/presentation/"
        expected = self._compare_tree(archive, f"{prefix}bundle/", self.bundle)
        trust_path = f"{prefix}trust.json"
        trust = json_object(archive.read(trust_path))
        if trust != {"publisherFingerprint": record["publisherFingerprint"],
                     "publisherKeySha256": sha256_file(self.bundle / PUBLISHER)}:
            raise ValueError("Packaged Presentation publisher trust differs from the approved input")
        expected.add(trust_path)
        actual = {name for name in archive.namelist() if name.startswith(prefix) and not name.endswith("/")}
        if actual != expected:
            raise ValueError("Unexpected files in the packaged Presentation directory")
        if vscode:
            expected.update(self._compare_tree(archive, f"{root}/presentation-java/", self.java))
        return expected


@dataclass(frozen=True)
class PresentationDistribution:
    registry: PrivateRegistry

    def prepare(self, digest: str, fingerprint: str, destination: Path, java_home: Path) -> None:
        if not re.fullmatch(DIGEST, digest) or not re.fullmatch(FINGERPRINT, fingerprint):
            raise ValueError("Set the approved Presentation OCI digest and publisher fingerprint")
        destination.mkdir(parents=True, exist_ok=False)
        with self.registry.connect() as (run, scratch):
            manifest_file = scratch / "manifest.json"
            run("manifest", "fetch", "--output", str(manifest_file), f"{PRESENTATION_REGISTRY}@{digest}")
            if digest != f"sha256:{sha256_file(manifest_file)}":
                raise ValueError("Presentation input manifest differs from its OCI digest")
            manifest = json_object(manifest_file.read_bytes())
            layers = manifest["layers"]
            if manifest["schemaVersion"] != 2 or manifest["artifactType"] != PRESENTATION_TYPE or len(layers) != 1:
                raise ValueError("Expected one standalone Presentation OCI bundle")
            layer = layers[0]
            if (layer["mediaType"] != "application/gzip" or not re.fullmatch(DIGEST, layer["digest"])
                    or not 1 <= layer["size"] <= BUNDLE_LIMIT):
                raise ValueError("Invalid signed Presentation bundle layer")
            payload = scratch / "bundle.tar.gz"
            run("blob", "fetch", "--output", str(payload), f"{PRESENTATION_REGISTRY}@{layer['digest']}")
            if payload.stat().st_size != layer["size"] or f"sha256:{sha256_file(payload)}" != layer["digest"]:
                raise ValueError("Presentation bundle differs from its pinned layer")
            self._extract(payload, destination / "bundle")

        subprocess.run([str(java_home / "bin/jlink"), "--add-modules",
                        "java.desktop,java.instrument,java.management,java.naming,java.net.http,"
                        "java.security.jgss,java.sql,"
                        "jdk.crypto.ec,jdk.httpserver,jdk.management,jdk.net,jdk.unsupported,jdk.zipfs",
                        "--strip-debug", "--no-header-files", "--no-man-pages", "--output", str(destination / "java")],
                       check=True)
        (destination / "input.json").write_text(json.dumps({
            "distributionDigest": digest, "publisherFingerprint": fingerprint,
        }) + "\n", encoding="utf-8")
        PresentationPackageInput(destination).record()

    @staticmethod
    def _extract(payload: Path, destination: Path) -> None:
        destination.mkdir()
        size = 0
        with open_tar(payload, mode="r|gz") as archive:
            for entry in archive:
                if entry.isdir() and entry.name in {".", "./"}:
                    continue
                name = entry.name.removeprefix("./")
                path = PurePosixPath(name)
                if (not path.parts or path.is_absolute() or ".." in path.parts or "\\" in name
                        or not (entry.isfile() or entry.isdir())):
                    raise ValueError("Presentation input contains an unsafe archive entry")
                output = destination.joinpath(*path.parts)
                if entry.isdir():
                    output.mkdir(parents=True, exist_ok=True)
                    continue
                size += entry.size
                if size > BUNDLE_LIMIT:
                    raise ValueError("Presentation bundle exceeds its unpacked size limit")
                output.parent.mkdir(parents=True, exist_ok=True)
                with archive.extractfile(entry) as source, output.open("xb") as target:
                    shutil.copyfileobj(source, target)
                output.chmod(0o755 if entry.mode & 0o111 else 0o644)
