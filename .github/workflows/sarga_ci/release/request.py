from dataclasses import dataclass
import re

from sarga_ci.commit.message import GitHistory
from sarga_ci.release.catalogue import CatalogueCommit
from sarga_ci.release.ci_evidence import CiAttempt
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.version import ReleaseVersion, StableVersion


@dataclass(frozen=True)
class ReleaseRequest:
    commit: str
    before: str
    version: str
    run_id: int
    attempt: int

    def dispatch(self, ref: str, history: GitHistory, github: GitHubRepository) -> None:
        self._verify_checkout(ref, history)
        if github.main_commit() != self.commit:
            print("Release request superseded by a newer main revision.")
            return
        self._verify_version(history, github)
        github.dispatch_release({
            "commit": self.commit,
            "before": self.before,
            "version": self.version,
            "ci-run": str(self.run_id),
            "ci-attempt": str(self.attempt),
        })

    def verify(self, ref: str, history: GitHistory, github: GitHubRepository, release_run: int) -> None:
        self._verify_checkout(ref, history)
        CiAttempt(github, self.commit, self.run_id, self.attempt).await_success(timeout=90)
        CatalogueCommit(history, self.commit, self.version, release_run).recover(github.main_commit())
        self._verify_version(history, github)

    def _verify_checkout(self, ref: str, history: GitHistory) -> None:
        if ref != "refs/heads/main":
            raise ValueError("Release requests require the main branch")
        if not re.fullmatch(r"[a-f0-9]{40}", self.commit):
            raise ValueError("Release commit must be a full Git SHA")
        if self.run_id < 1 or self.attempt < 1:
            raise ValueError("Release requests require the CI run and attempt IDs")
        StableVersion.parse(self.version)
        if self.commit != history.git("rev-parse", "HEAD"):
            raise ValueError("Release commit must match the CI checkout")

    def _verify_version(self, history: GitHistory, github: GitHubRepository) -> None:
        decision = ReleaseVersion(history, github.releases).plan(self.commit, self.before)
        if decision.version is None or str(decision.version) != self.version:
            raise ValueError("The release request no longer matches the version decision for main")
