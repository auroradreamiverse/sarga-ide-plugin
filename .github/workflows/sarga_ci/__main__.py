import argparse
import json
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree

from sarga_ci.build.coverage import CombinedCoverage
from sarga_ci.build.gradle import GradleBuild, GradleStage, GradleWrapper
from sarga_ci.commit.message import CommitMessageCheck
from sarga_ci.quality.checks import KotlinQuality
from sarga_ci.release.request import ReleaseRequest
from sarga_ci.scheduling.target import RunnerTarget
from sarga_ci.security.dependencies import DependencyScan
from sarga_ci.security.sast import StaticSecurityScan
from sarga_ci.security.supply_chain import SupplyChainCheck
from sarga_ci.tooling.executable import PinnedExecutable


def main() -> int:
    parser = argparse.ArgumentParser(description="Run Sarga IDE CI tasks")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("verify-wrapper")

    gradle = commands.add_parser("gradle")
    gradle.add_argument("stage", choices=[stage.name.lower().replace("_", "-") for stage in GradleStage])
    gradle.add_argument("--offline", action="store_true")

    coverage = commands.add_parser("prepare-coverage")
    coverage.add_argument("unit", type=Path)
    coverage.add_argument("integration", type=Path)
    commands.add_parser("verify-coverage")

    commands.add_parser("scan-dependencies")
    commands.add_parser("scan-sast")
    commands.add_parser("verify-supply-chain")

    adoption = commands.add_parser("record-quality-adoption")
    adoption.add_argument("revision")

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
                stage = GradleStage[args.stage.upper().replace("-", "_")]
                GradleBuild(wrapper).run(stage, offline=args.offline)
                if stage is GradleStage.QUALITY:
                    KotlinQuality(repository).run()
            case "prepare-coverage":
                CombinedCoverage(wrapper.directory).prepare(args.unit, args.integration)
            case "verify-coverage":
                CombinedCoverage(wrapper.directory).verify()
            case "scan-dependencies":
                DependencyScan(repository).run()
            case "scan-sast":
                StaticSecurityScan(repository).run()
            case "verify-supply-chain":
                SupplyChainCheck(repository).run()
            case "record-quality-adoption":
                KotlinQuality(repository).adopt(args.revision)
            case "commit-message":
                CommitMessageCheck(repository).run(args.revision)
            case "release-preflight":
                ReleaseRequest(args.commit, args.version, args.ref).verify(repository)
            case "select-runner":
                print(json.dumps(RunnerTarget(args.choice, args.event, args.ref).labels()))
            case "tool":
                manifest = repository / ".github/workflows/tools.toml"
                PinnedExecutable.load(manifest, args.name).run(args.arguments, repository)
    except (OSError, ValueError, KeyError, ElementTree.ParseError) as error:
        print(f"sarga-ci: {error}", file=sys.stderr)
        return 1
    except subprocess.CalledProcessError as error:
        return error.returncode if error.returncode > 0 else 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
