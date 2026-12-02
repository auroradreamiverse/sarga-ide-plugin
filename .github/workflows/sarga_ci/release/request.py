from dataclasses import dataclass
from pathlib import Path
import re
import subprocess


@dataclass(frozen=True)
class ReleaseRequest:
    commit: str
    version: str
    ref: str

    def verify(self, repository: Path) -> None:
        if self.ref != "refs/heads/main":
            raise ValueError("Release requests require the main branch")
        if not re.fullmatch(r"[a-f0-9]{40}", self.commit):
            raise ValueError("Release commit must be a full Git SHA")
        if not re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}", self.version):
            raise ValueError("Release version must be a stable MAJOR.MINOR.PATCH")
        head = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=repository, text=True, encoding="utf-8"
        ).strip()
        if self.commit != head:
            raise ValueError("Release commit must match the CI checkout")
