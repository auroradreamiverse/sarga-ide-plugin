from dataclasses import dataclass, replace
import json
from pathlib import Path
import re

from sarga_ci.release.candidate_sdk import OCI_DIGEST, REVISION, SOURCE, TITLE, VERSION
from sarga_ci.release.catalogue import json_object
from sarga_ci.release.ci_evidence import CiAttempt
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.packages import RECORD, checksum
from sarga_ci.release.presentation import FINGERPRINT, PRESENTATION_HOST
from sarga_ci.release.registry import PrivateRegistry
from sarga_ci.release.version import CANDIDATE_VERSION, STABLE_VERSION


PACKAGE = "sarga-ide-plugin-candidates"
REGISTRY = f"ghcr.io/auroradreamiverse/{PACKAGE}"
TYPE = "application/vnd.aurora.sarga.ide.candidate.v1"
RECEIPT = "candidate.json"


@dataclass(frozen=True)
class CandidateStage:
    github: GitHubRepository
    registry: PrivateRegistry
    commit: str
    version: str
    sdk_candidate: str | None

    def __post_init__(self) -> None:
        if (not re.fullmatch(CANDIDATE_VERSION, self.version) or not re.fullmatch(r"[a-f0-9]{40}", self.commit)
                or self.sdk_candidate is not None and not re.fullmatch(OCI_DIGEST, self.sdk_candidate)):
            raise ValueError("Invalid private candidate identity")

    @property
    def tag(self) -> str:
        return f"{REGISTRY}:candidate-{self.version}"

    def _require_private(self) -> None:
        repository = replace(self.github, token=self.registry.token)
        if not repository.owns_private_container("auroradreamiverse", PACKAGE):
            raise ValueError("Pre-provision the private sarga-ide-plugin-candidates GHCR package before staging")

    def lookup(self) -> str | None:
        self._require_private()
        with self.registry.connect() as (run, scratch):
            return self._lookup(run, scratch)

    def stage(self, directory: Path, verified: Path, sdk: dict, ci: dict) -> str:
        self._require_private()
        package_record = json_object((directory / RECORD).read_bytes())
        if package_record != json_object((verified / RECORD).read_bytes()):
            raise ValueError("The verified editor package receipt differs from the archives being staged")
        for log in ("vscode-host.log", "intellij-host.log"):
            if not (verified / log).stat().st_size:
                raise ValueError("Both editor verification logs are required")
        receipt = {"schemaVersion": 1, **package_record, "sargaSdk": sdk, "originatingCI": ci}
        self._validate(receipt)
        if set(path.name for path in directory.iterdir()) != {RECORD, *(m["file"] for m in receipt["packages"].values())}:
            raise ValueError("Candidate staging accepts exactly the verified editor packages and their receipt")
        for meta in receipt["packages"].values():
            path = directory / meta["file"]
            if path.is_symlink() or checksum(path) != meta["sha256"] or path.stat().st_size != meta["bytes"]:
                raise ValueError("The editor archive changed after package verification")
        with self.registry.connect() as (run, scratch):
            existing = self._lookup(run, scratch, expected=receipt)
            if existing:
                return existing
            record = directory / RECEIPT
            with record.open("x", encoding="utf-8") as file:
                file.write(json.dumps(receipt, sort_keys=True, indent=2) + "\n")
            source = f"https://github.com/{self.github.name}"
            arguments = [flag for key, value in ((SOURCE, source), (REVISION, self.commit), (VERSION, self.version))
                         for flag in ("--annotation", f"{key}={value}")]
            run("push", self.tag, "--artifact-type", TYPE, *arguments, f"{RECEIPT}:application/json",
                *(f"{meta['file']}:application/zip" for meta in receipt["packages"].values()), cwd=directory)
            staged = self._lookup(run, scratch, expected=receipt)
            if staged is None:
                raise ValueError("The private registry did not retain the candidate")
            return staged

    def _lookup(self, run, scratch: Path, *, expected: dict | None = None) -> str | None:
        descriptor = run("manifest", "fetch", "--descriptor", self.tag, missing_ok=True)
        if descriptor is None:
            return None
        digest = json_object(descriptor.encode())["digest"]
        if not re.fullmatch(OCI_DIGEST, digest):
            raise ValueError("The candidate registry returned an invalid digest")
        name = f"{REGISTRY}@{digest}"
        manifest_path = scratch / "manifest.json"
        manifest_path.unlink(missing_ok=True)
        run("manifest", "fetch", "--output", str(manifest_path), name)
        if f"sha256:{checksum(manifest_path)}" != digest:
            raise ValueError("The candidate manifest differs from its OCI digest")
        manifest = json_object(manifest_path.read_bytes())
        annotations = manifest["annotations"]
        if (manifest["schemaVersion"] != 2 or manifest["artifactType"] != TYPE
                or (annotations[SOURCE], annotations[REVISION], annotations[VERSION]) != (
                    f"https://github.com/{self.github.name}", self.commit, self.version)):
            raise ValueError("The staged candidate belongs to a different plugin commit or version")
        layers = {layer["annotations"][TITLE]: layer for layer in manifest["layers"]}
        if len(layers) != 3 or len(manifest["layers"]) != 3:
            raise ValueError("A candidate contains exactly a receipt and two archives")
        layer = layers[RECEIPT]
        if (layer["mediaType"] != "application/json" or not re.fullmatch(OCI_DIGEST, layer["digest"])
                or not 1 <= layer["size"] <= 1024**2):
            raise ValueError("The candidate receipt layer is invalid")
        path = scratch / RECEIPT
        path.unlink(missing_ok=True)
        run("blob", "fetch", "--output", str(path), f"{REGISTRY}@{layer['digest']}")
        if path.stat().st_size != layer["size"] or f"sha256:{checksum(path)}" != layer["digest"]:
            raise ValueError("The staged receipt differs from its OCI digest")
        record = json_object(path.read_bytes())
        self._validate(record)
        if expected is not None and record != expected:
            raise ValueError("The private registry staged a different candidate receipt")
        for item in record["packages"].values():
            archive = layers[item["file"]]
            if (archive["mediaType"] != "application/zip" or archive["size"] != item["bytes"]
                    or archive["digest"] != f"sha256:{item['sha256']}"):
                raise ValueError("The staged archive differs from the recorded candidate")
        origin = record["originatingCI"]
        attempt = CiAttempt(self.github, self.commit, origin["run"], origin["attempt"])
        completed = attempt.await_success(timeout=90)
        if attempt.evidence(started_at=completed["run_started_at"]) != origin:
            raise ValueError("The staged receipt differs from its verified originating CI attempt")
        return name

    def _validate(self, record: dict) -> None:
        sdk = record["sargaSdk"]
        presentation = record.get("presentation")
        if (not isinstance(presentation, dict)
                or set(presentation) != {"host", "version", "distributionDigest", "manifestSha256", "publisherFingerprint"}
                or presentation["host"] != PRESENTATION_HOST
                or not re.fullmatch(OCI_DIGEST, presentation["distributionDigest"])
                or not re.fullmatch(r"[a-f0-9]{64}", presentation["manifestSha256"])
                or not re.fullmatch(FINGERPRINT, presentation["publisherFingerprint"])
                or not re.fullmatch(r"[0-9][A-Za-z0-9.+-]{0,80}", presentation["version"])):
            raise ValueError("The candidate receipt requires a pinned macOS ARM64 Presentation bundle")
        core = self.version.partition("-rc.")[0]
        if (record["schemaVersion"] != 1 or record["commit"] != self.commit or record["version"] != self.version
                or record["manifestVersions"] != {"vscode": core, "intellij": self.version}
                or not re.fullmatch(r"[a-f0-9]{64}", record["catalogueDigest"])
                or not re.fullmatch(r"[a-f0-9]{40}", record["sargaSource"])
                or sdk["sourceRevision"] != record["sargaSource"]
                or not re.fullmatch(OCI_DIGEST, sdk["distributionDigest"])
                or not re.fullmatch(CANDIDATE_VERSION if self.sdk_candidate else STABLE_VERSION, sdk["version"])
                or self.sdk_candidate and self.sdk_candidate != sdk["distributionDigest"]
                or record["originatingCI"]["commit"] != self.commit):
            raise ValueError("The candidate receipt differs from the selected version, SDK, catalogue, or CI commit")
        names = {"vscode": f"sarga-ide-plugin-{self.version}.vsix",
                 "intellij": f"sarga-ide-plugin-intellij-{self.version}.zip"}
        if set(record["packages"]) != set(names):
            raise ValueError("The candidate receipt requires both editor archives")
        for editor, name in names.items():
            entry = record["packages"][editor]
            if (entry["file"] != name or not re.fullmatch(r"[a-f0-9]{64}", entry["sha256"])
                    or type(entry["bytes"]) is not int or entry["bytes"] < 1):
                raise ValueError("The candidate package record is invalid")
