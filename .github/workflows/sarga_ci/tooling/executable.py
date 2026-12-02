from contextlib import contextmanager
from dataclasses import dataclass
from hashlib import file_digest
from pathlib import Path
import platform
import shutil
import subprocess
import tarfile
from tempfile import TemporaryDirectory
import tomllib
from urllib.request import urlopen


@dataclass(frozen=True)
class PinnedExecutable:
    name: str
    url: str
    sha256: str
    archive_member: str

    @classmethod
    def load(cls, manifest: Path, name: str) -> "PinnedExecutable":
        platform_id = f"{platform.system().lower()}-{platform.machine().lower()}"
        with manifest.open("rb") as stream:
            tools = tomllib.load(stream)
        if name not in tools or platform_id not in tools[name]:
            raise ValueError(f"No pinned binary for {name} on {platform_id}")
        pin = tools[name][platform_id]
        return cls(name, pin["url"], pin["sha256"], pin.get("member", name))

    def run(self, arguments: list[str], repository: Path) -> None:
        with self.executable() as binary:
            subprocess.run([str(binary), *arguments], cwd=repository, check=True)

    @contextmanager
    def executable(self):
        with TemporaryDirectory(prefix="sarga-ci-tool-") as directory:
            scratch = Path(directory)
            archive = scratch / "binary.tar.gz"
            with urlopen(self.url, timeout=30) as response, archive.open("wb") as stream:
                shutil.copyfileobj(response, stream)
            with archive.open("rb") as stream:
                if file_digest(stream, "sha256").hexdigest() != self.sha256:
                    raise ValueError(f"{self.name} archive checksum mismatch")

            binary = scratch / self.name
            with tarfile.open(archive, "r:gz") as bundle:
                member = bundle.getmember(self.archive_member)
                if not member.isfile():
                    raise ValueError(f"Missing regular executable for {self.name}")
                with bundle.extractfile(member) as source, binary.open("wb") as target:
                    shutil.copyfileobj(source, target)
            binary.chmod(0o700)
            yield binary
