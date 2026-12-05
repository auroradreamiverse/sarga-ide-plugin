from hashlib import sha256
import json
from pathlib import Path
import tempfile
import unittest

from git_release_fixture import GitReleaseFixture
from sarga_ci.commit.message import GitHistory
from sarga_ci.release.catalogue import CatalogueBundle, CatalogueCommit, MANIFEST, RESOURCES
from sarga_ci.release.catalogue_source import (
    DISTRIBUTION_TYPE, SARGA_REPOSITORY, SargaSource,
)
from sarga_ci.release.version import StableVersion


class CatalogueReleaseTest(GitReleaseFixture, unittest.TestCase):
    def setUp(self) -> None:
        super().setUp()
        plugin = GitHistory(Path(__file__).resolve().parents[3])
        self.bundle = CatalogueBundle.at_commit(plugin, plugin.git("rev-parse", "HEAD"))

    def test_equal_catalogue_can_have_different_source_provenance(self) -> None:
        files = self.bundle.files.copy()
        manifest = json.loads(files[MANIFEST])
        manifest["sourceRevision"] = self.root
        files[MANIFEST] = json.dumps(manifest).encode()
        refreshed = CatalogueBundle.load(files.__getitem__)
        self.assertNotEqual(refreshed.source_revision, self.bundle.source_revision)
        self.assertTrue(refreshed.same_content(self.bundle))

    def test_manifest_binds_exact_bytes_of_both_dialects(self) -> None:
        for dialect in ("kotlin", "java"):
            with self.subTest(dialect=dialect):
                files = self.bundle.files.copy()
                files[f"catalogue-{dialect}.json"] += b" "
                with self.assertRaisesRegex(ValueError, f"{dialect} catalogue bytes differ"):
                    CatalogueBundle.load(files.__getitem__)

    def test_source_pins_manifest_digest_and_canonical_release_version(self) -> None:
        version = StableVersion(1, 2, 0)
        manifest = json.dumps({
            "artifactType": DISTRIBUTION_TYPE,
            "annotations": {
                "org.opencontainers.image.source": f"https://github.com/{SARGA_REPOSITORY}",
                "org.opencontainers.image.version": str(version),
                "org.opencontainers.image.revision": self.root,
            },
        }).encode()
        digest = f"sha256:{sha256(manifest).hexdigest()}"
        self.assertEqual(SargaSource.from_distribution(version, digest, manifest).revision, self.root)
        with self.assertRaisesRegex(ValueError, "identity differs"):
            SargaSource.from_distribution(StableVersion(1, 1, 0), digest, manifest)
        with self.assertRaisesRegex(ValueError, "failed digest verification"):
            SargaSource.from_distribution(version, digest, manifest + b"\n")

    def test_recorded_catalogue_commits_only_bundle_files_and_resumes_same_run(self) -> None:
        resource = self.git.repository / RESOURCES
        resource.mkdir(parents=True)
        for name in self.bundle.files:
            (resource / name).write_bytes(b"old")
        self.git.git("add", "--", str(RESOURCES))
        base = self.commit("feat(project): add project bootstrap")
        manifest = json.dumps({
            "artifactType": DISTRIBUTION_TYPE,
            "annotations": {
                "org.opencontainers.image.source": f"https://github.com/{SARGA_REPOSITORY}",
                "org.opencontainers.image.version": "1.2.0",
                "org.opencontainers.image.revision": self.bundle.source_revision,
            },
        }).encode()
        source = SargaSource.from_distribution(StableVersion(1, 2, 0), f"sha256:{sha256(manifest).hexdigest()}", manifest)
        record = CatalogueCommit(self.git, base, "1.0.0", 73)
        revision = record.create(self.bundle, source)
        changed = set(self.git.git("diff", "--name-only", base, revision).splitlines())
        self.assertEqual(changed, {str(RESOURCES / name) for name in self.bundle.files})
        self.assertTrue(self.git.change(revision).deferred)

        remote = tempfile.TemporaryDirectory()
        self.addCleanup(remote.cleanup)
        bare = GitHistory(Path(remote.name))
        bare.git("init", "--bare", "--initial-branch=main")
        self.git.git("remote", "add", "origin", remote.name)
        self.git.git("push", "origin", f"{base}:refs/heads/main")
        record.push(revision, "https://github.com", "local-git-fixture")
        self.assertEqual(bare.git("rev-parse", "refs/heads/main"), revision)

        recovered = record.recover(revision)
        self.assertEqual(recovered.bundle.content_digest, self.bundle.content_digest)
        self.assertEqual(recovered.source, source)
        with self.assertRaisesRegex(ValueError, "superseded"):
            CatalogueCommit(self.git, base, "1.0.0", 74).recover(revision)
