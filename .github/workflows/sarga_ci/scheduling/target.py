from dataclasses import dataclass
import re


@dataclass(frozen=True)
class RunnerTarget:
    choice: str
    event: str
    ref: str

    def labels(self) -> list[str]:
        if self.ref != "refs/heads/main" or self.event not in {"push", "workflow_dispatch"}:
            return ["ubuntu-24.04"]

        target = re.fullmatch(r"Linux Docker \((auto|[a-z0-9][a-z0-9-]*)\)", self.choice)
        if target is None:
            raise ValueError(f"Unknown Linux Docker runner choice: {self.choice}")

        labels = ["self-hosted", "Linux", "runnerctl", "aurora", "sarga-ide-plugin"]
        host = target.group(1)
        if host != "auto":
            labels.append(f"runnerctl-host-{host}")
        return labels
