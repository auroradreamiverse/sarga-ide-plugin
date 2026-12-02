from dataclasses import dataclass
from typing import Any, Callable, Iterable
import re

from sarga_ci.commit.message import GitHistory, VersionBump


STABLE_VERSION = r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}"


@dataclass(frozen=True, order=True)
class StableVersion:
    major: int
    minor: int
    patch: int

    @classmethod
    def parse(cls, text: str) -> "StableVersion":
        if not re.fullmatch(STABLE_VERSION, text):
            raise ValueError("Release version must be a stable MAJOR.MINOR.PATCH")
        major, minor, patch = (int(part) for part in text.split("."))
        return cls(major, minor, patch)

    def next(self, bump: VersionBump) -> "StableVersion":
        match bump:
            case VersionBump.MAJOR:
                return StableVersion(self.major + 1, 0, 0)
            case VersionBump.MINOR:
                return StableVersion(self.major, self.minor + 1, 0)
            case VersionBump.PATCH:
                return StableVersion(self.major, self.minor, self.patch + 1)
            case VersionBump.NONE:
                raise ValueError("A published release requires a version bump")

    def __str__(self) -> str:
        return f"{self.major}.{self.minor}.{self.patch}"


@dataclass(frozen=True)
class ReleaseDecision:
    commit: str
    before: str
    version: StableVersion | None
    status: str
    published_commit: str | None = None
    catalogue_only: bool = False

    def outputs(self) -> str:
        return f"commit={self.commit}\nbefore={self.before}\nversion={self.version or ''}\n"

    def summary(self) -> str:
        headline = f"Release eligible for {self.version}" if self.version else self.status
        return f"### {headline}\n\nChecked commit `{self.commit}`.\n"


@dataclass(frozen=True)
class ReleaseVersion:
    history: GitHistory
    releases: Callable[[], Iterable[dict[str, Any]]]

    def plan(self, commit: str, before: str = "") -> ReleaseDecision:
        head = self.history.change(commit)
        if head.deferred:
            return ReleaseDecision(commit, "", None, "Release deferred")
        if before and not re.fullmatch(r"[a-f0-9]{40}", before):
            raise ValueError("Expected a full previous-main SHA")
        baseline = self._published()
        history = self.history.git("rev-list", "--first-parent", commit).splitlines()
        published = None
        if baseline:
            published = self.history.git("rev-parse", f"refs/tags/{baseline[1]}^{{commit}}")
            if published not in history:
                raise ValueError("The highest stable published tag is outside the checked main history")

        pending = history[:history.index(published)] if published else history
        if not pending:
            return ReleaseDecision(commit, before, None, "Release already published")
        if not before:
            landed_count = 1
        elif before == "0" * 40:
            landed_count = len(pending)
        elif before in history:
            landed_count = history.index(before)
        else:
            raise ValueError("The previous main commit is outside the checked main history")

        landed = [head, *(self.history.change(revision) for revision in pending[1:landed_count])]
        if not landed_count or not any(change.bump and not change.deferred for change in landed):
            return ReleaseDecision(commit, before, None, "No release-worthy commit in this run")
        if baseline is None:
            return ReleaseDecision(commit, before, StableVersion(1, 0, 0), "Release eligible")

        changes = [*landed, *(self.history.change(revision) for revision in pending[landed_count:])]
        bump = max(change.bump for change in changes)
        catalogue_only = all(change.bump is VersionBump.NONE or change.catalogue_fix for change in changes)
        return ReleaseDecision(commit, before, baseline[0].next(bump), "Release eligible", published, catalogue_only)

    def _published(self) -> tuple[StableVersion, str] | None:
        stable = []
        for release in self.releases():
            tag = release["tag_name"]
            if (not release["draft"] and not release["prerelease"] and release["published_at"]
                    and re.fullmatch(f"v?{STABLE_VERSION}", tag)):
                stable.append((StableVersion.parse(tag.removeprefix("v")), tag))
        return max(stable, default=None)
