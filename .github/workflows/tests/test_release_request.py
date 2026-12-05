from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from unittest.mock import patch
from threading import Thread
import unittest

from sarga_ci.release.candidate_request import CandidateRequest
from sarga_ci.release.ci_evidence import CiAttempt, REQUIRED_JOBS
from sarga_ci.release.github import GitHubRepository
from sarga_ci.release.request import ReleaseRequest
from git_release_fixture import GitReleaseFixture


class ReleaseRequestTest(GitReleaseFixture, unittest.TestCase):
    # The release workflow needs authorization. Exercise its HTTP boundary on loopback.
    def setUp(self) -> None:
        super().setUp()
        owner = "fixture/sarga-ide-plugin"
        commit = self.commit("fix(catalogue): repair a completion import")
        self.request = ReleaseRequest(commit, self.root, "1.0.0", 73, 2)
        self.current_main = commit
        self.run = {
            "path": ".github/workflows/ci.yml@main",
            "head_branch": "main",
            "head_sha": commit,
            "head_repository": {"full_name": owner},
            "event": "push",
            "run_attempt": 2,
            "status": "completed",
            "conclusion": "success",
            "run_started_at": "2026-12-01T10:00:00Z",
        }
        self.received = []
        self.jobs = [{
            "id": index,
            "name": name,
            "status": "completed",
            "conclusion": "success",
        } for index, name in enumerate(sorted(REQUIRED_JOBS), 1)]
        fixture = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                payload = {
                    "git/ref/heads/main": {"object": {"sha": fixture.current_main}},
                    "actions/runs/73/attempts/2": fixture.run,
                    "actions/runs/73/attempts/2/jobs?per_page=100&page=1": {"jobs": fixture.jobs},
                    "releases?per_page=100&page=1": fixture.published_releases,
                }.get(self.path.removeprefix(f"/repos/{owner}/"))
                self.reply(payload, 200 if payload is not None else 404)

            def do_POST(self) -> None:
                size = int(self.headers["Content-Length"])
                fixture.received.append((self.path, json.loads(self.rfile.read(size))))
                self.reply({"workflow_run_id": 74})

            def reply(self, payload, status: int = 200) -> None:
                body = json.dumps(payload).encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, _format: str, *args) -> None:
                pass

        # Workflows construct their GitHub client from HTTPS runner variables.
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.addCleanup(server.server_close)
        worker = Thread(target=server.serve_forever)
        worker.start()
        self.addCleanup(worker.join)
        self.addCleanup(server.shutdown)
        self.github = GitHubRepository(f"http://127.0.0.1:{server.server_port}", owner, "fixture-token")

    def test_dispatch_carries_the_exact_successful_build_identity(self) -> None:
        self.request.dispatch("refs/heads/main", self.git, self.github)
        self.request.verify("refs/heads/main", self.git, self.github, 74)
        self.assertEqual(self.received, [(
            f"/repos/{self.github.name}/actions/workflows/release.yml/dispatches",
            {"ref": "main", "inputs": {
                "commit": self.request.commit, "before": self.root, "version": "1.0.0",
                "ci-run": "73", "ci-attempt": "2",
            }},
        )])

    def test_superseded_build_does_not_dispatch(self) -> None:
        self.current_main = self.root
        self.request.dispatch("refs/heads/main", self.git, self.github)
        self.assertFalse(self.received)

    def test_preflight_rejects_mismatched_ci_evidence(self) -> None:
        self.run["head_sha"] = self.root
        with self.assertRaisesRegex(ValueError, "expected CI run and attempt"):
            self.request.verify("refs/heads/main", self.git, self.github, 74)

    def test_preflight_rejects_failed_ci_for_the_matching_revision(self) -> None:
        self.run["conclusion"] = "failure"
        with self.assertRaisesRegex(ValueError, "CI attempt did not succeed"):
            self.request.verify("refs/heads/main", self.git, self.github, 74)

    def test_release_evidence_names_each_completed_gate(self) -> None:
        self.jobs = [dict(job, name={
            "build": "build / build",
            "quality": "quality / quality",
            "tests / combined coverage": "tests / combined coverage / coverage",
        }.get(job["name"], job["name"])) for job in self.jobs]
        attempt = CiAttempt(self.github, self.request.commit, 73, 2)
        attempt.await_success(timeout=2)
        record = attempt.evidence()
        self.assertEqual(record["commit"], self.request.commit)
        self.assertEqual(set(record["jobs"]), REQUIRED_JOBS)

    def test_candidate_dispatches_only_private_workflow_and_records_successful_attempt_time(self) -> None:
        commit = self.commit("fix(runtime): keep exact launch receipts", "Release: release-candidate")
        self.current_main = commit
        self.run["head_sha"] = commit
        candidate = CandidateRequest(commit, "1.0.0-rc.1", 73, 2)
        with patch.dict("os.environ", {"GITHUB_REF": "refs/heads/main"}):
            candidate.dispatch(self.git, self.github)
        self.assertEqual(candidate.evidence(self.github)["startedAt"], "2026-12-01T10:00:00Z")
        self.assertEqual(self.received, [(
            f"/repos/{self.github.name}/actions/workflows/candidate.yml/dispatches",
            {"ref": "main", "inputs": {
                "commit": commit, "version": "1.0.0-rc.1", "ci-run": "73", "ci-attempt": "2",
            }},
        )])
        with self.assertRaisesRegex(ValueError, "version decision"):
            ReleaseRequest(commit, self.root, "1.0.0", 73, 2).dispatch("refs/heads/main", self.git, self.github)
        self.assertEqual(len(self.received), 1)

    def test_release_evidence_rejects_missing_or_unsuccessful_gates(self) -> None:
        attempt = CiAttempt(self.github, self.request.commit, 73, 2)
        dependency_scan = next(job for job in self.jobs if job["name"] == "security / dependencies")
        dependency_scan["conclusion"] = "skipped"
        with self.assertRaisesRegex(ValueError, "unsuccessful for security / dependencies"):
            attempt.evidence()

        self.jobs.remove(dependency_scan)
        with self.assertRaisesRegex(ValueError, "missing security / dependencies"):
            attempt.evidence()
