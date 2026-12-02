from pathlib import Path
import tempfile

from sarga_ci.commit.message import GitHistory


def published(tag: str, *, draft: bool = False, prerelease: bool = False) -> dict:
    return {"tag_name": tag, "draft": draft, "prerelease": prerelease,
            "published_at": None if draft else "2026-12-01T10:00:00Z"}


class GitReleaseFixture:
    def setUp(self) -> None:
        checkout = tempfile.TemporaryDirectory()
        self.addCleanup(checkout.cleanup)
        self.git = GitHistory(Path(checkout.name))
        self.git.git("init", "--initial-branch=main")
        self.git.git("config", "user.name", "Integration Fixture")
        self.git.git("config", "user.email", "fixture@example.test")
        self.git.git("config", "commit.gpgsign", "false")
        self.git.git("config", "tag.gpgsign", "false")
        self.root = self.commit("chore: establish repository", "Release: no-release")
        self.published_releases = []

    def commit(self, subject: str, footer: str = "") -> str:
        message = f"{subject}\n\n  - Record the change visible to reviewers.\n\n{footer}\n"
        self.git.git("commit", "--allow-empty", "--file=-", message=message)
        return self.git.git("rev-parse", "HEAD")

    def mark_published(self, tag: str, revision: str) -> None:
        self.git.git("tag", "-a", tag, revision, "-m", f"Publish {tag}")
        self.published_releases.append(published(tag))
