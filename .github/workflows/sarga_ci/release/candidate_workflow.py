import json
import os
from pathlib import Path

from sarga_ci.commit.message import GitHistory
from sarga_ci.release.candidate_request import CandidateRequest
from sarga_ci.release.candidate_sdk import QualificationSdk
from sarga_ci.release.candidate_stage import CandidateStage
from sarga_ci.release.catalogue import CatalogueBundle, json_object
from sarga_ci.release.catalogue_source import SARGA_REPOSITORY
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.presentation import PresentationDistribution
from sarga_ci.release.registry import PrivateRegistry
from sarga_ci.tooling.executable import PinnedExecutable


def candidate(action: str, request: CandidateRequest, scratch: Path, repository: Path) -> str:
    history = GitHistory(repository)
    github = GitHubRepository.from_environment()
    if action == "dispatch":
        request.dispatch(history, github)
        return ""
    if os.environ.get("GITHUB_ACTOR") != "github-actions[bot]":
        raise ValueError("Private qualification requires an automatic CI dispatch")
    sdk_candidate = request.selection(history)
    oras = PinnedExecutable.load(repository / ".github/workflows/tools.toml", "oras")
    if action == "sdk":
        upstream = GitHubRepository(github.api, SARGA_REPOSITORY, os.environ["SARGA_READ_TOKEN"])
        sdk = QualificationSdk(upstream, oras).install(sdk_candidate, scratch / "sdk")
        (scratch / "sdk.json").write_text(json.dumps(sdk) + "\n", encoding="utf-8")
        home, launcher = QualificationSdk.paths(scratch / "sdk")
        return (f"source={sdk['sourceRevision']}\ndistribution={sdk['distributionDigest']}\n"
                f"home={home}\nlauncher={launcher}\n")
    if action == "presentation":
        token = os.environ["SARGA_IDE_CANDIDATE_TOKEN"]
        if not GitHubRepository(github.api, github.name, token).owns_private_container(
                "auroradreamiverse", "sarga-presentation"):
            raise ValueError("Provision the private signed Presentation input before qualification")
        PresentationDistribution(PrivateRegistry(oras, "auroradreamiverse", token)).prepare(
            os.environ["SARGA_PRESENTATION_BUNDLE_DIGEST"], os.environ["SARGA_PRESENTATION_PUBLISHER_FINGERPRINT"],
            scratch / "presentation", Path(os.environ["JAVA_HOME"]),
        )
        return ""
    if action == "catalogue":
        sdk = json_object((scratch / "sdk.json").read_bytes())
        bundle = CatalogueBundle.from_directory(scratch / "catalogue")
        if bundle.source_revision != sdk["sourceRevision"]:
            raise ValueError("The generated catalogue differs from the selected Sarga SDK revision")
        return f"digest={bundle.content_digest}\n"
    stage = CandidateStage(github, PrivateRegistry(oras, "auroradreamiverse", os.environ["SARGA_IDE_CANDIDATE_TOKEN"]),
                           request.commit, request.version, sdk_candidate)
    if action == "admit":
        evidence = request.evidence(github)
        reference = stage.lookup()
        if not reference:
            request.validate_version(history, github)
            scratch.mkdir(parents=True, exist_ok=False)
            (scratch / "ci.json").write_text(json.dumps(evidence) + "\n", encoding="utf-8")
    else:
        ci = json_object((scratch / "ci.json").read_bytes())
        if ci != request.evidence(github):
            raise ValueError("The successful CI attempt changed during qualification")
        sdk = json_object((scratch / "sdk.json").read_bytes())
        reference = stage.stage(scratch / "packages", scratch / "verification", sdk, ci)
    if reference:
        with Path(os.environ["GITHUB_STEP_SUMMARY"]).open("a", encoding="utf-8") as summary:
            summary.write(f"### Private editor candidate\n\n`{reference}`\n")
    return f"reference={reference or ''}\n"
