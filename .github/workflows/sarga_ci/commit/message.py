from dataclasses import dataclass
from enum import IntEnum
from pathlib import Path
import re
import subprocess


class VersionBump(IntEnum):
    NONE = 0
    PATCH = 1
    MINOR = 2
    MAJOR = 3


@dataclass(frozen=True)
class GitHistory:
    repository: Path

    def git(self, *arguments: str, message: str | None = None) -> str:
        return subprocess.check_output(
            ["git", *arguments], cwd=self.repository, input=message, text=True, encoding="utf-8"
        ).strip()

    def message(self, revision: str) -> str:
        if not re.fullmatch(r"[a-f0-9]{40}", revision):
            raise ValueError("Expected a full commit SHA")
        return self.git("show", "--no-patch", "--format=%B", f"{revision}^{{commit}}")

    def change(self, revision: str) -> "ConventionalChange":
        return self.parse_message(self.message(revision))

    def parse_message(self, message: str) -> "ConventionalChange":
        # Match the Conventional Commits alias before Git parses the final trailer block.
        normalized = re.sub(r"^BREAKING CHANGE:", "BREAKING-CHANGE:", message, flags=re.MULTILINE)
        return ConventionalChange.parse(message, self.git("interpret-trailers", "--parse", message=normalized))


@dataclass(frozen=True)
class ConventionalChange:
    bump: VersionBump
    deferred: bool
    catalogue_fix: bool
    candidate: bool = False
    sdk_candidate: str | None = None

    @classmethod
    def parse(cls, message: str, trailers: str) -> "ConventionalChange":
        fields = [line.partition(":") for line in trailers.splitlines()]
        release = trailer(message, trailers, "Release")
        if release not in (None, "no-release", "release-candidate"):
            raise ValueError("Release must be no-release or release-candidate")
        sdk_candidate = trailer(message, trailers, "Sarga-SDK-Digest")
        if sdk_candidate is not None and (release != "release-candidate"
                                         or not re.fullmatch(r"sha256:[a-f0-9]{64}", sdk_candidate)):
            raise ValueError("Sarga-SDK-Digest requires a release candidate and an immutable SHA-256 digest")

        subject = message.partition("\n")[0]
        conventional = re.fullmatch(r"([a-z]+)(?:\(([^)]+)\))?(!)?: .+", subject)
        breaking_footer = any(key == "BREAKING-CHANGE" and value.strip()
                              for key, _, value in fields)
        bump = VersionBump.NONE
        if conventional:
            if conventional.group(3) or breaking_footer:
                bump = VersionBump.MAJOR
            elif conventional.group(1) == "feat":
                bump = VersionBump.MINOR
            elif conventional.group(1) == "fix":
                bump = VersionBump.PATCH
        catalogue_fix = bump is VersionBump.PATCH and conventional is not None and conventional.group(2) == "catalogue"
        return cls(bump, release == "no-release", catalogue_fix, release == "release-candidate", sdk_candidate)


def trailer(message: str, trailers: str, name: str) -> str | None:
    pattern = re.compile(rf"^[ \t]*{re.escape(name)}[ \t]*[:=].*$", re.IGNORECASE | re.MULTILINE)
    declared = pattern.findall(message.partition("\n")[2])
    parsed = pattern.findall(trailers)
    if not declared and not parsed:
        return None
    if len(declared) != 1 or declared != parsed or not declared[0].startswith(f"{name}: "):
        raise ValueError(f"{name} requires exactly one canonical commit footer")
    return declared[0].removeprefix(f"{name}: ")


@dataclass(frozen=True)
class CommitMessageCheck:
    repository: Path

    def run(self, revision: str) -> None:
        history = GitHistory(self.repository)
        message = history.message(revision)
        config = self.repository / ".github/workflows/commitlint"
        subprocess.run(
            [str(config / "node_modules/.bin/commitlint"), "--config", str(config / ".commitlintrc.json")],
            cwd=config,
            input=message,
            text=True,
            encoding="utf-8",
            check=True,
        )
        history.parse_message(message)
