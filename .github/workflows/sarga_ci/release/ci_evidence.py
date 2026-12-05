from dataclasses import dataclass
from datetime import datetime
import re
from time import monotonic, sleep

from sarga_ci.commit.message import GitHistory
from sarga_ci.release.github import GitHubRepository


REQUIRED_JOBS = {
    "check-commit",
    "compile",
    "tests / unit",
    "tests / integration",
    "tests / combined coverage",
    "quality",
    "security / secrets",
    "security / sast",
    "security / dependencies",
    "security / supply-chain",
    "build",
}


def stage_name(job_name: str) -> str:
    pieces = job_name.split(" / ")
    if len(pieces) > 1 and (pieces[-1] == pieces[-2] or pieces[-2:] == ["combined coverage", "coverage"]):
        pieces.pop()
    return " / ".join(pieces)


@dataclass(frozen=True)
class CiAttempt:
    repository: GitHubRepository
    commit: str
    run: int
    attempt: int

    def await_success(self, timeout: int) -> dict:
        deadline = monotonic() + timeout
        while True:
            record = self.repository.ci_run(self.run, self.attempt)
            if (record["path"].partition("@")[0] != ".github/workflows/ci.yml"
                    or record["head_branch"] != "main"
                    or record["head_sha"] != self.commit
                    or record["head_repository"]["full_name"].casefold() != self.repository.name.casefold()
                    or record["event"] not in {"push", "workflow_dispatch"}
                    or record["run_attempt"] != self.attempt):
                raise ValueError("Release evidence does not identify the expected CI run and attempt on main")
            if record["status"] == "completed":
                if record["conclusion"] != "success":
                    raise ValueError("The originating CI attempt did not succeed")
                return record
            if monotonic() >= deadline:
                raise ValueError("The expected CI attempt did not finish in time")
            sleep(min(15, max(deadline - monotonic(), 0)))

    def evidence(self, *, started_at: str | None = None) -> dict:
        records = {}
        for job in self.repository.ci_jobs(self.run, self.attempt):
            stage = stage_name(job["name"])
            if stage not in REQUIRED_JOBS:
                continue
            if stage in records or job["status"] != "completed" or job["conclusion"] != "success":
                raise ValueError(f"Release CI evidence is ambiguous or unsuccessful for {stage}")
            records[stage] = job["id"]
        missing = REQUIRED_JOBS - records.keys()
        if missing:
            raise ValueError(f"Release CI evidence is missing {', '.join(sorted(missing))}")
        evidence = {"commit": self.commit, "run": self.run, "attempt": self.attempt, "jobs": records}
        if started_at is not None:
            if not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z", started_at):
                raise ValueError("Candidate evidence requires the UTC CI attempt start")
            datetime.fromisoformat(started_at)
            evidence["startedAt"] = started_at
        return evidence


@dataclass(frozen=True)
class ReleaseCiEvidence:
    repository: GitHubRepository
    history: GitHistory
    base: str
    release: str
    base_run: int
    base_attempt: int

    def collect(self) -> dict:
        if (not re.fullmatch(r"[a-f0-9]{40}", self.release)
                or self.history.git("rev-parse", "HEAD") != self.release
                or self.repository.main_commit() != self.release):
            raise ValueError("Release verification requires the selected current main revision")

        if self.release == self.base:
            selected = CiAttempt(self.repository, self.release, self.base_run, self.base_attempt)
        else:
            parents = self.history.git("rev-list", "--parents", "--max-count=1", self.release).split()
            if parents != [self.release, self.base] or not self.history.change(self.release).deferred:
                raise ValueError("The catalogue commit must directly extend the checked base and defer release")
            selected = self._find_or_dispatch()

        selected.await_success(timeout=45 * 60)
        if self.repository.main_commit() != self.release:
            raise ValueError("Release verification was superseded by a newer main revision")
        return selected.evidence()

    def _find_or_dispatch(self) -> CiAttempt:
        reusable = [run for run in self.repository.ci_runs(self.release)
                    if run["event"] in {"push", "workflow_dispatch"} and
                    (run["status"] != "completed" or run["conclusion"] == "success")]
        if reusable:
            run = max(reusable, key=lambda item: (item["conclusion"] == "success", item["id"]))
            return CiAttempt(self.repository, self.release, run["id"], run["run_attempt"])
        return CiAttempt(self.repository, self.release, self.repository.dispatch_ci(), 1)
