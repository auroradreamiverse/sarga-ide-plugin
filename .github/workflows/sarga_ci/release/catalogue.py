from base64 import b64encode
from dataclasses import dataclass
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import subprocess
from typing import Any, Callable

from sarga_ci.commit.message import GitHistory
from sarga_ci.release.catalogue_source import SargaSource
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.version import ReleaseVersion, StableVersion


RESOURCES = Path("implementation/sarga-ide-plugin/service/authoring/completion/src/main/resources/catalogue")
MANIFEST = "catalogue-manifest.json"
DIALECTS = ("java", "kotlin")
FILES = (MANIFEST, *(f"catalogue-{dialect}.json" for dialect in DIALECTS))
SCHEMA = 2


def canonical(value: Any) -> bytes:
    return (json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
            + "\n").encode()


def unique_object(fields: list[tuple[str, Any]]) -> dict[str, Any]:
    result = dict(fields)
    if len(result) != len(fields):
        raise ValueError("Catalogue contains duplicate JSON fields")
    return result


def json_object(raw: bytes) -> dict[str, Any]:
    value = json.loads(raw, object_pairs_hook=unique_object)
    if not isinstance(value, dict):
        raise ValueError("Catalogue must contain a JSON object")
    return value


@dataclass(frozen=True)
class CatalogueBundle:
    files: dict[str, bytes]
    source_revision: str
    content_digest: str
    availability: tuple[bool, ...]

    @classmethod
    def load(cls, read: Callable[[str], bytes]) -> "CatalogueBundle":
        files = {name: read(name) for name in FILES}
        manifest = json_object(files[MANIFEST])
        source = manifest["sourceRevision"]
        if manifest["schemaVersion"] != SCHEMA or not re.fullmatch(r"[a-f0-9]{40}", source):
            raise ValueError("Invalid catalogue manifest schema or source revision")
        dialects = manifest["dialects"]
        if set(dialects) != set(DIALECTS):
            raise ValueError("Catalogue bundle requires the Kotlin and Java dialects")
        semantic = {}
        availability = []
        for dialect in DIALECTS:
            name = f"catalogue-{dialect}.json"
            info = dialects[dialect]
            if info["file"] != name or info["sha256"] != sha256(files[name]).hexdigest():
                raise ValueError(f"{dialect} catalogue bytes differ from the manifest")
            document = json_object(files[name])
            if document["schemaVersion"] != SCHEMA or document["dialect"] != dialect:
                raise ValueError(f"{dialect} catalogue schema or dialect is unsupported")
            completion, grammar = document["completion"], document["highlighting"]["grammar"]
            if not isinstance(completion["modules"], list) or not grammar["patterns"]:
                raise ValueError(f"{dialect} catalogue is missing completion or highlighting data")
            available = any(module["entries"] for module in completion["modules"])
            if info["authoringAvailable"] is not available:
                raise ValueError(f"{dialect} catalogue availability differs from its manifest")
            semantic[dialect] = sha256(canonical(document)).hexdigest()
            availability.append(available)
        digest = sha256(canonical(semantic)).hexdigest()
        if manifest["contentDigest"] != digest:
            raise ValueError("Canonical catalogue content differs from the manifest")
        return cls(files, source, digest, tuple(availability))

    @classmethod
    def at_commit(cls, history: GitHistory, revision: str) -> "CatalogueBundle":
        return cls.load(lambda name: subprocess.check_output(
            ["git", "show", f"{revision}:{RESOURCES / name}"], cwd=history.repository
        ))

    @classmethod
    def from_directory(cls, directory: Path) -> "CatalogueBundle":
        if {path.name for path in directory.iterdir()} != set(FILES):
            raise ValueError("The generated catalogue directory must contain exactly the expected files")
        return cls.load(lambda name: (directory / name).read_bytes())

    def same_content(self, other: "CatalogueBundle") -> bool:
        return (self.content_digest, self.availability) == (other.content_digest, other.availability)


@dataclass(frozen=True)
class CatalogueRecording:
    commit: str
    source: SargaSource
    bundle: CatalogueBundle
    release: bool

    def outputs(self) -> str:
        return (f"commit={self.commit}\nsource={self.source.revision}\n"
                f"distribution={self.source.distribution}\ndigest={self.bundle.content_digest}\n"
                f"release={str(self.release).lower()}\n")


@dataclass(frozen=True)
class CatalogueCommit:
    history: GitHistory
    base: str
    version: str
    run_id: int

    def __post_init__(self) -> None:
        if not re.fullmatch(r"[a-f0-9]{40}", self.base) or self.run_id < 1:
            raise ValueError("A catalogue recording needs the exact CI base and a release run ID")
        StableVersion.parse(self.version)

    def recover(self, current: str) -> CatalogueRecording | None:
        if current == self.base:
            return None
        if not re.fullmatch(r"[a-f0-9]{40}", current):
            raise ValueError("Expected the current main SHA")
        parents = self.history.git("rev-list", "--parents", "--max-count=1", current).split()
        trailers = self.history.git("interpret-trailers", "--parse", message=self.history.message(current)).splitlines()
        expected = {f"Catalogue-Run: {self.run_id}", f"Catalogue-Version: {self.version}", "Release: no-release"}
        changes = set(self.history.git("diff", "--name-only", self.base, current).splitlines())
        if (parents != [current, self.base] or not expected.issubset(trailers)
                or not changes or changes - {str(RESOURCES / name) for name in FILES}):
            raise ValueError("Release request was superseded by a newer main revision")
        bundle = CatalogueBundle.at_commit(self.history, current)
        distribution, = [line.removeprefix("Sarga-Distribution: ") for line in trailers
                         if line.startswith("Sarga-Distribution: ")]
        return CatalogueRecording(current, SargaSource(bundle.source_revision, distribution), bundle, True)

    def create(self, bundle: CatalogueBundle, source: SargaSource) -> str:
        if (self.history.git("rev-parse", "HEAD") != self.base
                or self.history.git("status", "--porcelain", "--untracked-files=no")):
            raise ValueError("Catalogue recording requires a clean checkout of the checked main revision")
        resource = self.history.repository / RESOURCES
        for name, contents in bundle.files.items():
            (resource / name).write_bytes(contents)
        self.history.git("add", "--", *(str(RESOURCES / name) for name in FILES))
        message = (
            "fix(catalogue): refresh Sarga authoring catalogues\n\n"
            "  - Record the validated Kotlin and Java completion and highlighting bundle.\n\n"
            f"Catalogue-Run: {self.run_id}\nCatalogue-Version: {self.version}\n"
            f"Sarga-Distribution: {source.distribution}\nRelease: no-release\n"
        )
        self.history.git(
            "-c", "user.name=github-actions[bot]",
            "-c", "user.email=41898282+github-actions[bot]@users.noreply.github.com",
            "commit", "--no-gpg-sign", "--file=-", message=message,
        )
        return self.history.git("rev-parse", "HEAD")

    def push(self, revision: str, server_url: str, token: str) -> None:
        if self.history.git("rev-list", "--parents", "--max-count=1", revision).split() != [revision, self.base]:
            raise ValueError("Catalogue commit does not directly extend the checked revision")
        header = b64encode(f"x-access-token:{token}".encode()).decode()
        environment = dict(os.environ)
        environment.pop("GH_TOKEN", None)
        config_index = int(environment.get("GIT_CONFIG_COUNT", "0"))
        environment[f"GIT_CONFIG_KEY_{config_index}"] = f"http.{server_url.rstrip('/')}/.extraheader"
        environment[f"GIT_CONFIG_VALUE_{config_index}"] = f"AUTHORIZATION: basic {header}"
        environment["GIT_CONFIG_COUNT"] = str(config_index + 1)
        subprocess.run(["git", "push", f"--force-with-lease=refs/heads/main:{self.base}", "origin",
                        f"{revision}:refs/heads/main"], env=environment, cwd=self.history.repository, check=True)


@dataclass(frozen=True)
class CatalogueUpdate:
    record: CatalogueCommit
    repository: GitHubRepository

    def apply(self, before: str, source: SargaSource, bundle: CatalogueBundle, server_url: str) -> CatalogueRecording:
        existing = self.record.recover(self.repository.main_commit())
        if existing:
            return existing
        if bundle.source_revision != source.revision:
            raise ValueError("Generated catalogue does not identify the selected Sarga source")
        history = self.record.history
        decision = ReleaseVersion(history, self.repository.releases).plan(self.record.base, before)
        if str(decision.version) != self.record.version:
            raise ValueError("Catalogue recording requires the current authorized version decision")

        if decision.catalogue_only and decision.published_commit:
            published = CatalogueBundle.at_commit(history, decision.published_commit)
            if bundle.same_content(published):
                print("No catalogue update to release.")
                return CatalogueRecording(self.record.base, source, bundle, False)

        bundled = CatalogueBundle.at_commit(history, self.record.base)
        revision = self.record.base
        if bundled.files != bundle.files:
            revision = self.record.create(bundle, source)
            self.record.push(revision, server_url, self.repository.token)
        return CatalogueRecording(revision, source, bundle, True)
