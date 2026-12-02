from dataclasses import dataclass
from pathlib import Path, PurePosixPath
import os
import re
import shutil
import subprocess
import tarfile


def is_kotlin_source(path: PurePosixPath) -> bool:
    return (
        path.parts[0] == "implementation"
        and path.suffix in (".kt", ".kts")
        and not re.search(r"/src/[^/]+/resources/", path.as_posix())
    )


@dataclass(frozen=True)
class KotlinSources:
    repository: Path

    def snapshot(self, destination: Path) -> int:
        files = subprocess.check_output(
            ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard",
             "--", "implementation"],
            cwd=self.repository,
        )
        sources = {
            PurePosixPath(os.fsdecode(path)) for path in files.split(b"\0")
            if path and is_kotlin_source(PurePosixPath(os.fsdecode(path)))
        }
        count = 0
        for path in sorted(sources):
            source = self.repository / path
            if source.is_symlink():
                raise ValueError(f"Expected a regular Kotlin source: {path}")
            if source.is_file():
                dest = destination / path
                dest.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(source, dest)
                count += 1
        self.copy_style(destination)
        return count

    def baseline(self, revision: str, destination: Path) -> int:
        if not re.fullmatch(r"[a-f0-9]{40}", revision):
            raise ValueError("The quality adoption revision must be a full Git commit ID")
        history = subprocess.run(
            ["git", "merge-base", "--is-ancestor", revision, "HEAD"],
            cwd=self.repository, check=False,
        )
        if history.returncode:
            raise ValueError(f"The quality adoption commit {revision} must be in the checkout history")

        count = 0
        with subprocess.Popen(
            ["git", "archive", revision, "implementation"], cwd=self.repository,
            stdout=subprocess.PIPE,
        ) as process:
            with tarfile.open(fileobj=process.stdout, mode="r|") as archive:
                for entry in archive:
                    if entry.isfile() and is_kotlin_source(PurePosixPath(entry.name)):
                        archive.extract(entry, path=destination, filter="data")
                        count += 1
            if process.wait():
                raise ValueError(f"Could not read the pinned Kotlin quality baseline {revision}")
        self.copy_style(destination)
        return count

    def copy_style(self, destination: Path) -> None:
        shutil.copyfile(self.repository / ".editorconfig", destination / ".editorconfig")
