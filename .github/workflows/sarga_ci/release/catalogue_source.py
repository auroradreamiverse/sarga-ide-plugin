from dataclasses import dataclass
from hashlib import sha256
import json
from pathlib import Path
import re
from typing import Any

from sarga_ci.commit.message import GitHistory
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.registry import PrivateRegistry
from sarga_ci.release.version import STABLE_VERSION, StableVersion
from sarga_ci.tooling.executable import PinnedExecutable


SARGA_REPOSITORY = "auroradreamiverse/sarga"
BOOTSTRAP_REVISION = "e1378f32e0e4f00198fbd9dddfecd724246dfb9c"
DISTRIBUTION_TYPE = "application/vnd.aurora.sarga.distribution.v1"
DISTRIBUTION_REGISTRY = f"ghcr.io/{SARGA_REPOSITORY}"


@dataclass(frozen=True)
class SargaSource:
    revision: str
    distribution: str = "bootstrap"

    def __post_init__(self) -> None:
        if not re.fullmatch(r"[a-f0-9]{40}", self.revision):
            raise ValueError("Sarga source requires a full Git SHA")
        if self.distribution == "bootstrap":
            if self.revision != BOOTSTRAP_REVISION:
                raise ValueError("Sarga bootstrap SHA differs from the approved pin")
        elif not re.fullmatch(r"sha256:[a-f0-9]{64}", self.distribution):
            raise ValueError("Sarga stable sources require a verified distribution digest")

    def verify_checkout(self, checkout: Path) -> None:
        history = GitHistory(checkout)
        if history.git("rev-parse", "HEAD") != self.revision or history.git("status", "--porcelain"):
            raise ValueError("Sarga checkout differs from the selected clean source revision")
        if self.distribution != "bootstrap":
            history.git("merge-base", "--is-ancestor", self.revision, "refs/remotes/origin/main")

    @classmethod
    def from_distribution(cls, version: StableVersion, digest: str, raw_manifest: bytes) -> "SargaSource":
        if digest != f"sha256:{sha256(raw_manifest).hexdigest()}":
            raise ValueError("Sarga stable distribution manifest failed digest verification")
        manifest = json.loads(raw_manifest)
        annotations = manifest["annotations"]
        if (manifest["artifactType"] != DISTRIBUTION_TYPE
                or annotations["org.opencontainers.image.source"] != f"https://github.com/{SARGA_REPOSITORY}"
                or annotations["org.opencontainers.image.version"] != str(version)):
            raise ValueError("Sarga stable distribution identity differs from the selected version")
        return cls(annotations["org.opencontainers.image.revision"], digest)


@dataclass(frozen=True)
class SargaSourceResolver:
    repository: GitHubRepository
    oras: PinnedExecutable

    def select(self) -> SargaSource:
        self.repository.main_commit()
        if not self.repository.owns_private_container("auroradreamiverse", "sarga"):
            return SargaSource(BOOTSTRAP_REVISION)

        with PrivateRegistry(self.oras, "auroradreamiverse", self.repository.token).connect() as (run, scratch):
            listing = json.loads(run("repo", "tags", DISTRIBUTION_REGISTRY, "--format", "json"))
            tags = listing["tags"]
            if tags is None:
                tags = []
            if not isinstance(tags, list) or not all(isinstance(tag, str) for tag in tags):
                raise ValueError("Expected a complete list of Sarga distribution tags")
            stable = [StableVersion.parse(tag) for tag in tags if re.fullmatch(STABLE_VERSION, tag)]
            if not stable:
                return SargaSource(BOOTSTRAP_REVISION)
            version = max(stable)
            descriptor = json.loads(run("manifest", "fetch", "--descriptor", f"{DISTRIBUTION_REGISTRY}:{version}"))
            digest = descriptor["digest"]
            if not re.fullmatch(r"sha256:[a-f0-9]{64}", digest):
                raise ValueError("Invalid Sarga distribution manifest digest")
            manifest = scratch / "manifest.json"
            run("manifest", "fetch", "--output", str(manifest), f"{DISTRIBUTION_REGISTRY}@{digest}")
            return SargaSource.from_distribution(version, digest, manifest.read_bytes())
