from contextlib import contextmanager
from dataclasses import dataclass, field
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory

from sarga_ci.tooling.executable import PinnedExecutable


@dataclass(frozen=True)
class PrivateRegistry:
    oras: PinnedExecutable
    username: str
    token: str = field(repr=False)

    @contextmanager
    def connect(self):
        with self.oras.executable() as executable, TemporaryDirectory(prefix="sarga-registry-") as directory:
            scratch = Path(directory)
            config = scratch / "registry.json"
            environment = dict(os.environ)
            for key in ("SARGA_READ_TOKEN", "SARGA_IDE_CANDIDATE_TOKEN", "GH_TOKEN", "GITHUB_TOKEN"):
                environment.pop(key, None)

            def run(*args: str, stdin: str | None = None, cwd: Path | None = None,
                    missing_ok: bool = False) -> str | None:
                result = subprocess.run(
                    [str(executable), *args, "--registry-config", str(config)],
                    input=stdin, env=environment, timeout=600, capture_output=True, text=True, encoding="utf-8", cwd=cwd,
                )
                if result.returncode:
                    error = result.stderr.lower()
                    if missing_ok and ("manifest_unknown" in error or "manifest unknown" in error
                                       or "404 not found" in error):
                        return None
                    raise ValueError(f"Private registry rejected an ORAS {args[0]} request")
                return result.stdout

            run("login", "ghcr.io", "--username", self.username, "--password-stdin", stdin=self.token + "\n")
            yield run, scratch
