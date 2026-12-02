import argparse
import json
from pathlib import Path
import subprocess
import sys

from sarga_ci.build.gradle import GradleBuild, GradleStage, GradleWrapper
from sarga_ci.commit.message import CommitMessageCheck
from sarga_ci.release.request import ReleaseRequest
from sarga_ci.scheduling.target import RunnerTarget
from sarga_ci.tooling.executable import PinnedExecutable


def main() -> int:
    parser = argparse.ArgumentParser(description="Run Sarga IDE CI tasks")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("verify-wrapper")

    gradle = commands.add_parser("gradle")
    gradle.add_argument("stage", choices=[stage.name.lower() for stage in GradleStage])
    gradle.add_argument("--offline", action="store_true")

    commit = commands.add_parser("commit-message")
    commit.add_argument("revision")

    release = commands.add_parser("release-preflight")
    release.add_argument("commit")
    release.add_argument("version")
    release.add_argument("ref")

    select_runner = commands.add_parser("select-runner")
    select_runner.add_argument("choice")
    select_runner.add_argument("event")
    select_runner.add_argument("ref")

    tool = commands.add_parser("tool")
    tool.add_argument("name")
    tool.add_argument("arguments", nargs=argparse.REMAINDER)

    args = parser.parse_args()
    repository = Path(__file__).resolve().parents[3]
    wrapper = GradleWrapper(repository / "implementation")
    try:
        match args.command:
            case "verify-wrapper":
                wrapper.verify()
            case "gradle":
                GradleBuild(wrapper).run(GradleStage[args.stage.upper()], offline=args.offline)
            case "commit-message":
                CommitMessageCheck(repository).run(args.revision)
            case "release-preflight":
                ReleaseRequest(args.commit, args.version, args.ref).verify(repository)
            case "select-runner":
                print(json.dumps(RunnerTarget(args.choice, args.event, args.ref).labels()))
            case "tool":
                manifest = repository / ".github/workflows/tools.toml"
                PinnedExecutable.load(manifest, args.name).run(args.arguments, repository)
    except (OSError, ValueError, KeyError) as error:
        print(f"sarga-ci: {error}", file=sys.stderr)
        return 1
    except subprocess.CalledProcessError as error:
        return error.returncode if error.returncode > 0 else 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
