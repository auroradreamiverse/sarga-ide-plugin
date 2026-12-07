from hashlib import sha256
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from sarga_ci.release.candidate_sdk import REVISION, SOURCE, TITLE, VERSION
from sarga_ci.release.candidate_stage import CandidateStage, REGISTRY, TYPE
from sarga_ci.release.ci_evidence import REQUIRED_JOBS


def digest(raw: bytes) -> str:
    return f"sha256:{sha256(raw).hexdigest()}"


class FixtureCi:
    """Local responses for the GitHub attempt that the private registry receipt references."""

    name = "auroradreamiverse/sarga-ide-plugin"

    def __init__(self) -> None:
        self.started_at = "2026-12-01T10:00:00Z"
        self.commit = "d" * 40
        self.jobs = {job: identifier for identifier, job in enumerate(sorted(REQUIRED_JOBS), 1)}

    def ci_run(self, run: int, attempt: int) -> dict:
        assert run == 60 and attempt == 2
        return {"path": ".github/workflows/ci.yml@main", "head_branch": "main", "head_sha": self.commit,
                "head_repository": {"full_name": self.name}, "event": "push", "run_attempt": attempt,
                "status": "completed", "conclusion": "success", "run_started_at": self.started_at}

    def ci_jobs(self, run: int, attempt: int):
        assert run == 60 and attempt == 2
        return [{"id": number, "name": job, "status": "completed", "conclusion": "success"}
                for job, number in self.jobs.items()]


class FixtureRegistry:
    """Only the external ORAS lookup is substituted. Receipt and OCI digests use real bytes."""

    def __init__(self, ci: FixtureCi) -> None:
        version = "1.5.0-rc.2"
        self.sdk = "sha256:" + "2" * 64
        self.layers = []
        self.blobs = {}
        self.annotations = {SOURCE: f"https://github.com/{ci.name}", REVISION: ci.commit, VERSION: version}
        vscode, intellij = f"sarga-ide-plugin-{version}.vsix", f"sarga-ide-plugin-intellij-{version}.zip"
        vscode_layer = self.layer(vscode, b"recorded VSIX bytes", "application/zip")
        idea_layer = self.layer(intellij, b"recorded IntelliJ ZIP bytes", "application/zip")
        self.receipt = {
            "schemaVersion": 1, "commit": ci.commit, "version": version,
            "manifestVersions": {"vscode": "1.5.0", "intellij": version},
            "catalogueDigest": "a" * 64, "sargaSource": "b" * 40,
            "sargaSdk": {"sourceRevision": "b" * 40, "distributionDigest": self.sdk, "version": "2.0.0-rc.3"},
            "presentation": {"host": "macos-arm64", "version": "1.0.0",
                             "distributionDigest": "sha256:" + "3" * 64, "manifestSha256": "4" * 64,
                             "publisherFingerprint": "C" * 40},
            "originatingCI": {"commit": ci.commit, "run": 60, "attempt": 2, "jobs": ci.jobs, "startedAt": ci.started_at},
            "packages": {editor: {"file": layer["annotations"][TITLE], "bytes": layer["size"],
                                  "sha256": layer["digest"].removeprefix("sha256:")}
                         for editor, layer in (("vscode", vscode_layer), ("intellij", idea_layer))},
        }

    def layer(self, name: str, data: bytes, kind: str) -> dict:
        identity = digest(data)
        layer = {"annotations": {TITLE: name}, "mediaType": kind, "digest": identity, "size": len(data)}
        self.blobs[identity] = data
        self.layers.append(layer)
        return layer

    def __call__(self, *arguments: str, missing_ok: bool = False):
        if arguments[:3] == ("manifest", "fetch", "--descriptor"):
            self.layers = [layer for layer in self.layers if layer["annotations"][TITLE] != "candidate.json"]
            self.layer("candidate.json", json.dumps(self.receipt).encode(), "application/json")
            self.manifest = json.dumps({"schemaVersion": 2, "artifactType": TYPE, "annotations": self.annotations,
                                        "layers": self.layers}).encode()
            return json.dumps({"digest": digest(self.manifest)})
        if arguments[:2] == ("manifest", "fetch"):
            assert arguments[-1] == f"{REGISTRY}@{digest(self.manifest)}"
            Path(arguments[3]).write_bytes(self.manifest)
            return ""
        if arguments[:2] == ("blob", "fetch"):
            Path(arguments[3]).write_bytes(self.blobs[arguments[-1].split("@")[-1]])
            return ""
        raise AssertionError(f"Unexpected registry operation {arguments}")


class CandidateStageTest(unittest.TestCase):
    def setUp(self) -> None:
        self.ci = FixtureCi()
        self.registry = FixtureRegistry(self.ci)
        self.stage = CandidateStage(self.ci, self.registry, self.ci.commit, "1.5.0-rc.2", self.registry.sdk)
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.scratch = Path(temp.name)

    def test_retry_reuses_the_original_digest_pinned_archives(self) -> None:
        first = self.stage._lookup(self.registry, self.scratch)
        self.assertEqual(self.stage._lookup(self.registry, self.scratch), first)
        self.assertEqual(first, f"{REGISTRY}@{digest(self.registry.manifest)}")

    def test_mismatched_sdk_archive_and_ci_attempt_fail_retry(self) -> None:
        self.registry.receipt["sargaSdk"]["distributionDigest"] = "sha256:" + "3" * 64
        with self.assertRaisesRegex(ValueError, "selected version, SDK"):
            self.stage._lookup(self.registry, self.scratch)
        self.registry.receipt["sargaSdk"]["distributionDigest"] = self.registry.sdk
        editor = self.registry.receipt["packages"]["vscode"]
        original = editor["sha256"]
        editor["sha256"] = "f" * 64
        with self.assertRaisesRegex(ValueError, "archive differs"):
            self.stage._lookup(self.registry, self.scratch)
        editor["sha256"] = original
        self.ci.started_at = "2026-12-01T10:01:00Z"
        with self.assertRaisesRegex(ValueError, "originating CI"):
            self.stage._lookup(self.registry, self.scratch)
