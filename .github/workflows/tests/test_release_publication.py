from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from urllib.parse import parse_qs, urlsplit
from zipfile import ZipFile

from git_release_fixture import GitReleaseFixture
from sarga_ci.release.github import GitHubRepository, GitHubRequestError
from sarga_ci.release.publication import CHECKSUMS, MANIFEST, GitHubPublication, ReleaseIdentity, StagedRelease


class PublicationTest(GitReleaseFixture, unittest.TestCase):
    def setUp(self) -> None:
        super().setUp()
        self.head = self.commit("feat(authoring): add typed game templates")
        self.identity = ReleaseIdentity(self.head, "1.0.0", 73)
        self.snapshot = self._stage()
        self.tag = None
        self.draft = None
        self.assets = {}
        self.interrupted = None
        self.writes = []
        self.github = self._github("fixture/sarga-ide-plugin")

    def _stage(self) -> StagedRelease:
        stage = TemporaryDirectory()
        self.addCleanup(stage.cleanup)
        directory = Path(stage.name)
        packages = {}
        root = Path(__file__).resolve().parents[3]
        for editor, name in self.identity.archive_names().items():
            file = directory / name
            with ZipFile(file, "w") as archive:
                if editor == "vscode":
                    archive.write(root / "implementation/sarga-ide-plugin/adapter/vscode/package.json",
                                  "extension/package.json")
                else:
                    archive.write(root / "implementation/sarga-ide-plugin/adapter/intellij/"
                                  "src/main/resources/META-INF/plugin.xml", "META-INF/plugin.xml")
            contents = file.read_bytes()
            packages[editor] = {"file": name, "bytes": len(contents), "sha256": sha256(contents).hexdigest()}
        manifest = {
            "schemaVersion": 1, "checkedBase": self.head, "version": self.identity.version,
            "tag": self.identity.tag, "releaseRun": self.identity.run, "commit": self.head,
            "changes": [{"sha": self.head, "subject": "feat(authoring): add typed game templates"}],
            "catalogueDigest": "1" * 64, "sargaSource": self.root, "packages": packages,
        }
        (directory / MANIFEST).write_text(json.dumps(manifest), encoding="utf-8")
        assembled = StagedRelease(self.identity, directory, manifest)
        (directory / CHECKSUMS).write_text(assembled.checksums(), encoding="utf-8")
        return StagedRelease.load(self.identity, directory)

    def _github(self, name: str) -> GitHubRepository:
        fixture = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                self.route()

            def do_POST(self) -> None:
                self.route()

            def do_PATCH(self) -> None:
                self.route()

            def do_DELETE(self) -> None:
                self.route()

            def route(self) -> None:
                parsed = urlsplit(self.path)
                path = parsed.path.removeprefix(f"/repos/{name}/")
                raw = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                query = parse_qs(parsed.query)
                status, payload = fixture._respond(self.command, path, query, raw)
                self.send_response(status)
                data = json.dumps(payload).encode() if status != 204 else b""
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, _format: str, *args) -> None:
                pass

        # The network boundary is local because the production endpoint creates a real release.
        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.addCleanup(server.server_close)
        worker = Thread(target=server.serve_forever)
        worker.start()
        self.addCleanup(worker.join)
        self.addCleanup(server.shutdown)
        url = f"http://127.0.0.1:{server.server_port}"
        return GitHubRepository(url, name, "fixture-token", uploads_api=url)

    def _respond(self, method: str, path: str, query: dict, raw: bytes) -> tuple[int, dict | list | None]:
        if method != "GET":
            self.writes.append((method, path))
        match method, path:
            case "GET", "actions/runs/73/artifacts":
                return 200, {"total_count": 1, "artifacts": [
                    {"id": 812, "name": self.identity.artifact_name, "expired": False},
                ]}
            case "GET", "git/ref/heads/main":
                return 200, {"object": {"sha": self.head}}
            case "GET", "git/ref/tags/v1.0.0":
                if self.tag:
                    return 200, {"object": {"type": "commit", "sha": self.tag}}
                return 404, {}
            case "POST", "git/refs":
                self.tag = json.loads(raw)["sha"]
                return 201, {"ref": "refs/tags/v1.0.0"}
            case "GET", "releases":
                return 200, [] if self.draft is None else [self.draft]
            case "POST", "releases":
                self.draft = dict(json.loads(raw), id=924, published_at=None, html_url="https://example.test/v1.0.0")
                return 201, self.draft
            case "GET", "releases/924/assets":
                return 200, list(self.assets.values())
            case "POST", "releases/924/assets":
                name, = query["name"]
                asset = {"id": 1000 + len(self.assets), "name": name,
                         "state": "uploaded", "size": len(raw), "digest": f"sha256:{sha256(raw).hexdigest()}"}
                if name == self.interrupted:
                    self.interrupted = None
                    self.assets[name] = dict(asset, state="starter", size=0, digest=None)
                    return 502, {}
                self.assets[name] = asset
                return 201, asset
            case "DELETE", delete if delete.startswith("releases/assets/"):
                asset_id = int(path.rpartition("/")[2])
                name, = [name for name, asset in self.assets.items() if asset["id"] == asset_id]
                del self.assets[name]
                return 204, None
            case "PATCH", "releases/924":
                self.draft.update(json.loads(raw), published_at="2026-12-03T00:00:00Z")
                return 200, self.draft
        return 404, {}

    def test_partial_upload_resumes_using_the_original_stage_and_tag(self) -> None:
        publication = GitHubPublication(self.github, self.snapshot)
        self.assertEqual(self.identity.find_stage(self.github), 812)
        publication.tag()
        publication.tag()
        interrupted = self.identity.archive_names()["intellij"]
        self.interrupted = interrupted
        with self.assertRaisesRegex(GitHubRequestError, "HTTP 502"):
            publication.publish()
        self.assertTrue(self.draft["draft"])
        self.assertEqual(self.assets[interrupted]["state"], "starter")

        self.assertEqual(publication.publish(), "https://example.test/v1.0.0")
        self.assertFalse(self.draft["draft"])
        self.assertEqual(set(self.assets), set(self.snapshot.asset_paths()))
        self.assertEqual(self.writes.count(("POST", "git/refs")), 1)
        self.assertEqual(self.writes.count(("POST", "releases")), 1)
        self.assertEqual(self.writes.count(("POST", "releases/924/assets")), 5)

        before = list(self.writes)
        publication.publish()
        self.assertEqual(self.writes, before)

    def test_preexisting_tag_for_another_revision_cannot_be_changed(self) -> None:
        self.tag = self.root
        publication = GitHubPublication(self.github, self.snapshot)
        with self.assertRaisesRegex(ValueError, "exact verified commit"):
            publication.tag()
        self.assertEqual(self.tag, self.root)
        self.assertFalse(self.writes)

    def test_changed_stage_bytes_fail_before_contacting_the_provider(self) -> None:
        archive = self.snapshot.directory / self.identity.archive_names()["vscode"]
        archive.write_bytes(archive.read_bytes() + b"changed")
        with self.assertRaisesRegex(ValueError, "archive bytes differ"):
            StagedRelease.load(self.identity, self.snapshot.directory)
        self.assertFalse(self.writes)
