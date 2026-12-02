from dataclasses import dataclass
import json
from pathlib import Path
import re
import shutil
from typing import Any

from sarga_ci.commit.message import GitHistory
from sarga_ci.release.catalogue import CatalogueCommit, json_object
from sarga_ci.release.ci_evidence import REQUIRED_JOBS
from sarga_ci.release.github import GitHubRepository, GitHubRequestError
from sarga_ci.release.packages import EditorPackageBuild, RECORD, checksum
from sarga_ci.release.version import ReleaseVersion, StableVersion


MANIFEST = "release.json"
CHECKSUMS = "SHA256SUMS"


@dataclass(frozen=True)
class ReleaseIdentity:
    base: str
    version: str
    run: int

    def __post_init__(self) -> None:
        StableVersion.parse(self.version)
        if not re.fullmatch(r"[a-f0-9]{40}", self.base) or self.run < 1:
            raise ValueError("A release requires the complete checked base and workflow run ID")

    @property
    def tag(self) -> str:
        return f"v{self.version}"

    @property
    def artifact_name(self) -> str:
        return f"staged-editor-release-{self.version}"

    def find_stage(self, repository: GitHubRepository) -> int | None:
        records = repository.run_artifacts(self.run, self.artifact_name)
        if not records:
            return None
        if len(records) != 1 or records[0]["name"] != self.artifact_name or records[0]["expired"]:
            raise ValueError("Cannot recover the unique immutable release stage for this run")
        return int(records[0]["id"])

    def archive_names(self) -> dict[str, str]:
        return {"vscode": f"sarga-ide-plugin-{self.version}.vsix",
                "intellij": f"sarga-ide-plugin-intellij-{self.version}.zip"}


@dataclass(frozen=True)
class StagedRelease:
    identity: ReleaseIdentity
    directory: Path
    record: dict[str, Any]

    @classmethod
    def load(cls, identity: ReleaseIdentity, directory: Path) -> "StagedRelease":
        expected = {*identity.archive_names().values(), MANIFEST, CHECKSUMS}
        if {path.name for path in directory.iterdir()} != expected or any(
            path.is_symlink() or not path.is_file() for path in directory.iterdir()
        ):
            raise ValueError("Release stage must contain the two original archives, manifest and checksums")

        record = json_object((directory / MANIFEST).read_bytes())
        if (record["schemaVersion"] != 1 or record["checkedBase"] != identity.base
                or record["version"] != identity.version or record["tag"] != identity.tag
                or record["releaseRun"] != identity.run or not re.fullmatch(r"[a-f0-9]{40}", record["commit"])):
            raise ValueError("The stage belongs to a different release identity")

        for editor, name in identity.archive_names().items():
            meta = record["packages"][editor]
            path = directory / name
            if (meta["file"] != name or meta["sha256"] != checksum(path)
                    or meta["bytes"] != path.stat().st_size):
                raise ValueError(f"{editor} archive bytes differ from the staged release manifest")

        stage = cls(identity, directory, record)
        if (directory / CHECKSUMS).read_text(encoding="utf-8") != stage.checksums():
            raise ValueError("The release stage checksum list differs from the original files")
        return stage

    @property
    def commit(self) -> str:
        return self.record["commit"]

    def checksums(self) -> str:
        members = [*self.identity.archive_names().values(), MANIFEST]
        return "".join(f"{checksum(self.directory / name)}  {name}\n" for name in sorted(members))

    def asset_paths(self) -> dict[str, Path]:
        return {name: self.directory / name for name in (*self.identity.archive_names().values(), MANIFEST, CHECKSUMS)}

    def body(self) -> str:
        details = self.record
        commits = "\n".join(f"- {entry['subject']} (`{entry['sha'][:7]}`)" for entry in details["changes"])
        return (
            "## Downloads\n\n"
            "- VS Code extension (`.vsix`)\n"
            "- IntelliJ IDEA plugin (`.zip`)\n\n"
            f"## Changes\n\n{commits}\n\n"
            "## Build provenance\n\n"
            f"- Plugin commit `{self.commit}`\n"
            f"- Sarga source `{details['sargaSource']}`\n"
            f"- Catalogue SHA-256 `{details['catalogueDigest']}`\n"
            f"- Release manifest SHA-256 `{checksum(self.directory / MANIFEST)}`\n"
            f"- Release workflow run `{self.identity.run}`\n"
        )


@dataclass(frozen=True)
class ReleaseStage:
    identity: ReleaseIdentity
    repository: GitHubRepository
    history: GitHistory

    def prepare(
        self, before: str, build: EditorPackageBuild, packages: Path, evidence: Path, destination: Path,
        distribution: str, artifacts: dict,
    ) -> StagedRelease:
        main = self.repository.main_commit()
        if main != build.commit:
            raise ValueError("The verified release revision is no longer current main")
        CatalogueCommit(self.history, self.identity.base, self.identity.version, self.identity.run).recover(main)
        decision = ReleaseVersion(self.history, self.repository.releases).plan(self.identity.base, before)
        if decision.version is None or str(decision.version) != self.identity.version:
            raise ValueError("Release staging requires the authorized version decision")

        receipt = build.verify_receipt(packages)
        ci = self._verification(evidence, receipt)
        sarga_source = receipt["sargaSource"]
        if not re.fullmatch(r"bootstrap|sha256:[a-f0-9]{64}", distribution):
            raise ValueError("Unrecognized Sarga source distribution")
        for artifact in artifacts.values():
            if artifact["id"] < 1 or not re.fullmatch(r"sha256:[a-f0-9]{64}", artifact["digest"]):
                raise ValueError("Expected the immutable package and verification artifact identities")
        record = {
            "schemaVersion": 1,
            **receipt,
            "tag": self.identity.tag,
            "checkedBase": self.identity.base,
            "releaseRun": self.identity.run,
            "sargaSource": sarga_source,
            "sargaDistribution": distribution,
            "ci": ci,
            "actionsArtifacts": artifacts,
            "changes": self._changes(build.commit, decision.published_commit),
        }
        destination.mkdir(parents=True)
        for name in self.identity.archive_names().values():
            shutil.copyfile(packages / name, destination / name)
        (destination / MANIFEST).write_text(json.dumps(record, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        stage = StagedRelease(self.identity, destination, record)
        (destination / CHECKSUMS).write_text(stage.checksums(), encoding="utf-8")
        return StagedRelease.load(self.identity, destination)

    def _verification(self, evidence: Path, receipt: dict[str, Any]) -> dict[str, Any]:
        if json_object((evidence / RECORD).read_bytes()) != receipt:
            raise ValueError("The verified bytes do not match the selected editor packages")
        ci = json_object((evidence / "ci.json").read_bytes())
        if (ci["commit"] != receipt["commit"] or set(ci["jobs"]) != REQUIRED_JOBS
                or ci["run"] < 1 or ci["attempt"] < 1):
            raise ValueError("Release staging requires completed CI gates for the exact archive commit")
        for name in ("vscode-host.log", "intellij-host.log"):
            if not (evidence / name).stat().st_size:
                raise ValueError(f"Missing native editor evidence: {name}")
        scope = json_object((evidence / "scope.json").read_bytes())
        if (scope["expectedPackages"] <= 0 or scope["scannedPackages"] != scope["expectedPackages"]
                or scope["unscannedPackages"] or scope["findings"].get("HIGH") or scope["findings"].get("CRITICAL")
                or checksum(evidence / "packaged.cdx.json") != scope["sbomSha256"]):
            raise ValueError("Release staging requires successful packaged-dependency verification")
        return ci

    def _changes(self, commit: str, previous: str | None) -> list[dict[str, str]]:
        span = f"{previous}..{commit}" if previous else commit
        return [
            {"sha": sha, "subject": subject}
            for sha, subject in (line.split("\t", 1) for line in
                                 self.history.git("log", "--first-parent", "--format=%H%x09%s", span).splitlines())
        ]


@dataclass(frozen=True)
class GitHubPublication:
    repository: GitHubRepository
    stage: StagedRelease

    def tag(self) -> None:
        selected = self.repository.tag_commit(self.stage.identity.tag)
        if selected is None:
            if self.repository.main_commit() != self.stage.commit:
                raise ValueError("The staged release no longer identifies current main")
            try:
                self.repository.create_tag(self.stage.identity.tag, self.stage.commit)
            except GitHubRequestError as error:
                if error.status not in {409, 422}:
                    raise
        self._require_tag()

    def publish(self) -> str:
        self._require_tag()
        release = self._draft()
        release_id = release["id"]
        expected = self.stage.asset_paths()
        existing = self._assets(release_id, expected)
        for name, path in expected.items():
            previous = existing.get(name)
            if previous is not None and previous["state"] == "uploaded":
                self._verify_asset(previous, path)
                continue
            if not release["draft"]:
                raise ValueError(f"The published release does not have a verified {name} asset")
            if previous is not None:
                if previous["state"] != "starter" or previous["size"] != 0 or previous.get("digest"):
                    raise ValueError(f"Unexpected state of the staged {name} asset")
                self.repository.delete_empty_asset(previous["id"])
            self._verify_asset(self.repository.upload_release_asset(release_id, path), path)

        attached = self._assets(release_id, expected)
        if set(attached) != set(expected):
            raise ValueError("GitHub draft does not contain every staged release asset")
        for name, asset in attached.items():
            self._verify_asset(asset, expected[name])
        self._require_tag()
        if release["draft"]:
            release = self.repository.publish_release_draft(release_id)
        self._require_release(release)
        if release["draft"] or not release["published_at"]:
            raise ValueError("GitHub has not marked the release as published")
        return release["html_url"]

    def _draft(self) -> dict[str, Any]:
        matches = [record for record in self.repository.releases() if record["tag_name"] == self.stage.identity.tag]
        if len(matches) > 1:
            raise ValueError("Multiple GitHub releases claim the staged tag")
        if matches:
            draft = matches[0]
        else:
            draft = self.repository.create_release_draft({
                "tag_name": self.stage.identity.tag,
                "target_commitish": self.stage.commit,
                "name": f"Sarga IDE Plugin {self.stage.identity.tag}",
                "body": self.stage.body(),
                "draft": True,
                "prerelease": False,
            })
        self._require_release(draft)
        return draft

    def _require_tag(self) -> None:
        if self.repository.tag_commit(self.stage.identity.tag) != self.stage.commit:
            raise ValueError("The release tag does not identify the exact verified commit")

    def _require_release(self, release: dict[str, Any]) -> None:
        if (release["tag_name"] != self.stage.identity.tag or release["prerelease"]
                or release["body"] != self.stage.body()):
            raise ValueError("GitHub release metadata differs from the staged release")

    def _assets(self, release: int, expected: dict[str, Path]) -> dict[str, dict[str, Any]]:
        assets: dict[str, dict[str, Any]] = {}
        for record in self.repository.release_assets(release):
            name = record["name"]
            if name in assets or name not in expected:
                raise ValueError(f"Unexpected or duplicate GitHub release asset {name}")
            assets[name] = record
        return assets

    def _verify_asset(self, asset: dict[str, Any], path: Path) -> None:
        if (asset["name"] != path.name or asset["state"] != "uploaded"
                or asset["size"] != path.stat().st_size or asset.get("digest") != f"sha256:{checksum(path)}"):
            raise ValueError(f"GitHub asset {path.name} differs from the staged bytes")
