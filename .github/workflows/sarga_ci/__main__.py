import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree

from sarga_ci.build.coverage import CombinedCoverage
from sarga_ci.build.gradle import GradleBuild, GradleStage, GradleWrapper
from sarga_ci.commit.message import CommitMessageCheck, GitHistory
from sarga_ci.quality.checks import KotlinQuality
from sarga_ci.release.candidate_request import CandidateRequest
from sarga_ci.release.candidate_workflow import candidate
from sarga_ci.release.catalogue import CatalogueBundle, CatalogueCommit, CatalogueUpdate
from sarga_ci.release.catalogue_source import SARGA_REPOSITORY, SargaSource, SargaSourceResolver
from sarga_ci.release.ci_evidence import ReleaseCiEvidence
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.packages import EditorPackageBuild
from sarga_ci.release.presentation import PresentationPackageInput
from sarga_ci.release.publication import GitHubPublication, ReleaseIdentity, ReleaseStage, StagedRelease
from sarga_ci.release.request import ReleaseRequest
from sarga_ci.release.verification import PackageInspection
from sarga_ci.release.version import ReleaseVersion
from sarga_ci.scheduling.target import RunnerTarget
from sarga_ci.security.dependencies import DependencyScan
from sarga_ci.security.sast import StaticSecurityScan
from sarga_ci.security.supply_chain import SupplyChainCheck
from sarga_ci.tooling.executable import PinnedExecutable


def write_workflow_output(text: str) -> None:
    with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
        output.write(text)


def catalogue_source(record: CatalogueCommit, github: GitHubRepository) -> None:
    recording = record.recover(github.main_commit())
    if recording:
        source, recovered = recording.source, "true"
    else:
        token = os.environ.get("SARGA_READ_TOKEN")
        if not token:
            raise ValueError("SARGA_READ_TOKEN requires read access to the private Sarga repository and packages")
        upstream = GitHubRepository(github.api, SARGA_REPOSITORY, token)
        tools = record.history.repository / ".github/workflows/tools.toml"
        source = SargaSourceResolver(upstream, PinnedExecutable.load(tools, "oras")).select()
        recovered = "false"
    write_workflow_output(f"source={source.revision}\ndistribution={source.distribution}\nrecovered={recovered}\n")



def release_identity(base: str, version: str) -> ReleaseIdentity:
    if os.environ.get("GITHUB_REF") != "refs/heads/main" or os.environ.get("GITHUB_ACTOR") != "github-actions[bot]":
        raise ValueError("Publication requires a release-eligible CI dispatch on main")
    return ReleaseIdentity(base, version, int(os.environ["GITHUB_RUN_ID"]))


def artifact_identity(name: str) -> dict:
    digest = os.environ[f"{name}_ARTIFACT_DIGEST"].removeprefix("sha256:")
    return {"id": int(os.environ[f"{name}_ARTIFACT_ID"]), "digest": f"sha256:{digest}"}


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

    version = commands.add_parser("release-version")
    version.add_argument("commit")
    version.add_argument("before", nargs="?", default="")

    release = commands.add_parser("release-request")
    release.add_argument("action", choices=["dispatch", "verify"])
    release.add_argument("ref")
    release.add_argument("commit")
    release.add_argument("before")
    release.add_argument("version")
    release.add_argument("run_id", type=int)
    release.add_argument("attempt", type=int)

    qualification = commands.add_parser("candidate")
    qualification.add_argument("action", choices=["dispatch", "admit", "sdk", "presentation", "catalogue", "stage"])
    qualification.add_argument("commit")
    qualification.add_argument("version")
    qualification.add_argument("run", type=int)
    qualification.add_argument("attempt", type=int)
    qualification.add_argument("scratch", type=Path)

    source = commands.add_parser("catalogue-source")
    record = commands.add_parser("catalogue-record")
    for command in (source, record):
        command.add_argument("commit")
        command.add_argument("version")
        command.add_argument("run_id", type=int)
    record.add_argument("before")
    record.add_argument("source")
    record.add_argument("distribution")
    record.add_argument("generated", type=Path)

    checkout = commands.add_parser("verify-sarga-source")
    checkout.add_argument("source")
    checkout.add_argument("distribution")
    checkout.add_argument("checkout", type=Path)

    packages = commands.add_parser("editor-packages")
    packages.add_argument("commit")
    packages.add_argument("version")
    packages.add_argument("directory", type=Path)
    packages.add_argument("--catalogue-digest", default="")
    packages.add_argument("--sarga-source", default="")
    packages.add_argument("--reuse", action="store_true")
    packages.add_argument("--offline", action="store_true")
    packages.add_argument("--catalogue-directory", type=Path)
    packages.add_argument("--presentation-input", type=PresentationPackageInput)

    ci = commands.add_parser("release-ci-evidence")
    ci.add_argument("base")
    ci.add_argument("commit")
    ci.add_argument("run", type=int)
    ci.add_argument("attempt", type=int)
    ci.add_argument("report", type=Path)

    verification = commands.add_parser("verify-editor-packages")
    verification.add_argument("commit")
    verification.add_argument("version")
    verification.add_argument("catalogue_digest")
    verification.add_argument("sarga_source")
    verification.add_argument("packages", type=Path)
    verification.add_argument("evidence", type=Path)
    verification.add_argument("--catalogue-directory", type=Path)
    verification.add_argument("--presentation-input", type=PresentationPackageInput)

    lookup = commands.add_parser("find-staged-release")
    stage = commands.add_parser("stage-release")
    staged = commands.add_parser("use-staged-release")
    for command in (lookup, stage, staged):
        command.add_argument("base")
        command.add_argument("version")
    stage.add_argument("commit")
    stage.add_argument("before")
    stage.add_argument("catalogue_digest")
    stage.add_argument("sarga_source")
    stage.add_argument("distribution")
    stage.add_argument("packages", type=Path)
    stage.add_argument("evidence", type=Path)
    stage.add_argument("directory", type=Path)
    staged.add_argument("action", choices=["validate", "tag", "publish"])
    staged.add_argument("directory", type=Path)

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
            case "release-version":
                decision = ReleaseVersion(
                    GitHistory(repository), lambda: GitHubRepository.from_environment().releases()
                ).plan(args.commit, args.before)
                print(decision.summary(), end="")
                write_workflow_output(decision.outputs())
                with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a", encoding="utf-8") as summary:
                    summary.write(decision.summary())
            case "release-request":
                request = ReleaseRequest(args.commit, args.before, args.version, args.run_id, args.attempt)
                github, history = GitHubRepository.from_environment(), GitHistory(repository)
                if args.action == "dispatch":
                    request.dispatch(args.ref, history, github)
                else:
                    request.verify(args.ref, history, github, int(os.environ["GITHUB_RUN_ID"]))
            case "candidate":
                request = CandidateRequest(args.commit, args.version, args.run, args.attempt)
                outputs = candidate(args.action, request, args.scratch, repository)
                if outputs:
                    write_workflow_output(outputs)
            case "catalogue-source" | "catalogue-record":
                github = GitHubRepository.from_environment()
                record = CatalogueCommit(GitHistory(repository), args.commit, args.version, args.run_id)
                if args.command == "catalogue-source":
                    catalogue_source(record, github)
                else:
                    existing = record.recover(github.main_commit())
                    if existing is None:
                        source = SargaSource(args.source, args.distribution)
                        existing = CatalogueUpdate(record, github).apply(
                            args.before, source, CatalogueBundle.from_directory(args.generated),
                            os.environ["GITHUB_SERVER_URL"],
                        )
                    write_workflow_output(existing.outputs())
                    summary = ("Catalogue recorded for the selected release." if existing.release
                               else "No catalogue update to release.")
                    with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a", encoding="utf-8") as output:
                        output.write(f"### {summary}\n\n`{existing.commit}` · `{existing.bundle.content_digest}`\n")
            case "verify-sarga-source":
                SargaSource(args.source, args.distribution).verify_checkout(args.checkout)
            case "editor-packages":
                build = EditorPackageBuild(GitHistory(repository), args.commit, args.version,
                                           args.catalogue_digest, args.sarga_source, args.catalogue_directory,
                                           args.presentation_input)
                if args.reuse:
                    build.verify_receipt(args.directory)
                else:
                    build.build(args.directory, offline=args.offline)
            case "release-ci-evidence":
                github = GitHubRepository.from_environment()
                evidence = ReleaseCiEvidence(github, GitHistory(repository), args.base, args.commit,
                                             args.run, args.attempt).collect()
                args.report.parent.mkdir(parents=True, exist_ok=True)
                args.report.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
            case "verify-editor-packages":
                build = EditorPackageBuild(GitHistory(repository), args.commit, args.version,
                                           args.catalogue_digest, args.sarga_source, args.catalogue_directory,
                                           args.presentation_input)
                components = PackageInspection(build).verify(args.packages, args.evidence)
                DependencyScan(repository).scan_bom(args.evidence / "packaged.cdx.json", components, args.evidence)
            case "find-staged-release":
                github = GitHubRepository.from_environment()
                identity = release_identity(args.base, args.version)
                selected = identity.find_stage(github)
                write_workflow_output(f"artifact-id={selected or ''}\n")
            case "stage-release":
                github = GitHubRepository.from_environment()
                identity = release_identity(args.base, args.version)
                history = GitHistory(repository)
                build = EditorPackageBuild(history, args.commit, args.version, args.catalogue_digest, args.sarga_source)
                ReleaseStage(identity, github, history).prepare(
                    args.before, build, args.packages, args.evidence, args.directory, args.distribution,
                    {"build": artifact_identity("BUILD"), "verification": artifact_identity("VERIFY")},
                )
            case "use-staged-release":
                identity = release_identity(args.base, args.version)
                release = StagedRelease.load(identity, args.directory)
                if args.action == "validate":
                    write_workflow_output(f"commit={release.commit}\n")
                else:
                    if GitHistory(repository).git("rev-parse", "HEAD") != release.commit:
                        raise ValueError("The workflow checkout differs from the verified release commit")
                    publication = GitHubPublication(GitHubRepository.from_environment(), release)
                    if args.action == "tag":
                        publication.tag()
                    else:
                        url = publication.publish()
                        print(f"Published {identity.tag} at {url}")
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
