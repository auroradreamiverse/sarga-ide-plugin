from dataclasses import dataclass
import os
import re

from sarga_ci.commit.message import GitHistory
from sarga_ci.release.ci_evidence import CiAttempt
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.version import CANDIDATE_VERSION, ReleaseVersion


@dataclass(frozen=True)
class CandidateRequest:
    commit: str
    version: str
    run: int
    attempt: int

    def selection(self, history: GitHistory) -> str | None:
        if (os.environ["GITHUB_REF"] != "refs/heads/main" or not re.fullmatch(r"[a-f0-9]{40}", self.commit)
                or not re.fullmatch(CANDIDATE_VERSION, self.version) or self.run < 1 or self.attempt < 1
                or history.git("rev-parse", "HEAD") != self.commit):
            raise ValueError("A candidate requires the exact checked main commit and CI attempt")
        change = history.change(self.commit)
        if not change.candidate:
            raise ValueError("The main commit did not explicitly request a private candidate")
        return change.sdk_candidate

    def validate_version(self, history: GitHistory, github: GitHubRepository) -> None:
        decision = ReleaseVersion(history, github.releases).plan(self.commit)
        if decision.candidate_version != self.version or decision.version is not None:
            raise ValueError("The main commit did not request the planned private candidate")

    def dispatch(self, history: GitHistory, github: GitHubRepository) -> None:
        self.selection(history)
        if github.main_commit() != self.commit:
            print("Candidate request superseded by a newer main revision.")
            return
        self.validate_version(history, github)
        github.dispatch_candidate({"commit": self.commit, "version": self.version,
                                   "ci-run": str(self.run), "ci-attempt": str(self.attempt)})

    def evidence(self, github: GitHubRepository) -> dict:
        attempt = CiAttempt(github, self.commit, self.run, self.attempt)
        run = attempt.await_success(timeout=90)
        return attempt.evidence(started_at=run["run_started_at"])
