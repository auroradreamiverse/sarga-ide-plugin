from dataclasses import dataclass
from pathlib import Path
import re
import subprocess


@dataclass(frozen=True)
class CommitMessageCheck:
    repository: Path

    def run(self, revision: str) -> None:
        if not re.fullmatch(r"[a-f0-9]{40}", revision):
            raise ValueError("Expected a full commit SHA")
        message = subprocess.check_output(
            ["git", "show", "--no-patch", "--format=%B", f"{revision}^{{commit}}"],
            cwd=self.repository,
            text=True,
            encoding="utf-8",
        )
        config = self.repository / ".github/workflows/commitlint"
        subprocess.run(
            [str(config / "node_modules/.bin/commitlint"), "--config", str(config / ".commitlintrc.json")],
            cwd=config,
            input=message,
            text=True,
            encoding="utf-8",
            check=True,
        )
        trailers = subprocess.run(
            ["git", "interpret-trailers", "--parse"],
            cwd=self.repository,
            input=message,
            text=True,
            encoding="utf-8",
            capture_output=True,
            check=True,
        ).stdout
        release_trailers = [
            line for line in trailers.splitlines() if line.partition(":")[0].casefold() == "release"
        ]
        if release_trailers and release_trailers != ["Release: no-release"]:
            raise ValueError("Use a single 'Release: no-release' trailer to defer release")
