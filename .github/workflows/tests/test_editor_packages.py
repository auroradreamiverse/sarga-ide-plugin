from hashlib import sha256
import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from git_release_fixture import GitReleaseFixture
from sarga_ci.commit.message import GitHistory
from sarga_ci.release.catalogue import CatalogueBundle, RESOURCES
from sarga_ci.release.packages import EditorPackageBuild, RECORD


PLUGIN = Path(__file__).resolve().parents[3]
VSCODE = PLUGIN / "implementation/sarga-ide-plugin/adapter/vscode"
STAGE = PLUGIN / "implementation/build-logic/scripts/stage-vscode-manifests.mjs"


class EditorPackagesTest(GitReleaseFixture, unittest.TestCase):
    def test_vscode_version_changes_only_the_staged_package_identity(self) -> None:
        before = (VSCODE / "package.json").read_bytes()
        locked = (VSCODE / "package-lock.json").read_bytes()

        with TemporaryDirectory() as output:
            subprocess.run(["node", str(STAGE), output, "1.2.3"], cwd=VSCODE, check=True)
            generated = json.loads((Path(output) / "package.json").read_bytes())
            generated_lock = json.loads((Path(output) / "package-lock.json").read_bytes())

        self.assertEqual(generated.pop("version"), "1.2.3")
        self.assertEqual(generated_lock.pop("version"), "1.2.3")
        self.assertEqual(generated_lock["packages"][""].pop("version"), "1.2.3")
        expected = json.loads(before)
        expected.pop("version")
        expected_lock = json.loads(locked)
        expected_lock.pop("version")
        expected_lock["packages"][""].pop("version")
        self.assertEqual(generated, expected)
        self.assertEqual(generated_lock, expected_lock)
        self.assertEqual((VSCODE / "package.json").read_bytes(), before)
        self.assertEqual((VSCODE / "package-lock.json").read_bytes(), locked)

    def test_reuse_detects_archive_changes(self) -> None:
        plugin = GitHistory(PLUGIN)
        bundle = CatalogueBundle.at_commit(plugin, plugin.git("rev-parse", "HEAD"))
        resource = self.git.repository / RESOURCES
        resource.mkdir(parents=True)
        for file, contents in bundle.files.items():
            (resource / file).write_bytes(contents)
        self.git.git("add", "--", str(RESOURCES))
        commit = self.commit("test(packaging): pin the actual bundled catalogue")
        build = EditorPackageBuild(self.git, commit, "1.0.0", bundle.content_digest, bundle.source_revision)

        with TemporaryDirectory() as output:
            packages = {}
            root = Path(output)
            for editor, name, member in (
                ("vscode", "sarga-ide-plugin-1.0.0.vsix", "extension/package.json"),
                ("intellij", "sarga-ide-plugin-intellij-1.0.0.zip", "adapter.intellij/META-INF/plugin.xml"),
            ):
                archive = root / name
                with ZipFile(archive, "w") as stream:
                    if editor == "vscode":
                        stream.write(VSCODE / "package.json", member)
                    else:
                        stream.write(PLUGIN / "implementation/sarga-ide-plugin/adapter/intellij/"
                                     "src/main/resources/META-INF/plugin.xml", member)
                contents = archive.read_bytes()
                packages[editor] = {"file": name, "bytes": len(contents), "sha256": sha256(contents).hexdigest()}
            (root / RECORD).write_text(json.dumps({
                "commit": commit, "version": "1.0.0", "catalogueDigest": bundle.content_digest,
                "sargaSource": bundle.source_revision, "packages": packages,
            }), encoding="utf-8")
            build.verify_receipt(root)

            with ZipFile(root / packages["vscode"]["file"], "a") as stream:
                stream.writestr("extension/extra.json", "{}")
            with self.assertRaisesRegex(ValueError, "receipt differs"):
                build.verify_receipt(root)

    def test_candidate_maps_vscode_manifest_version_and_retains_full_archive_names(self) -> None:
        plugin = GitHistory(PLUGIN)
        bundle = CatalogueBundle.at_commit(plugin, plugin.git("rev-parse", "HEAD"))
        with TemporaryDirectory() as output:
            root = Path(output)
            catalogue = root / "catalogue"
            catalogue.mkdir()
            for name, contents in bundle.files.items():
                (catalogue / name).write_bytes(contents)
            build = EditorPackageBuild(self.git, self.root, "1.2.3-rc.2",
                                       bundle.content_digest, bundle.source_revision, catalogue)
            manifests = root / "manifests"
            subprocess.run(["node", str(STAGE), str(manifests), build.vscode_version], cwd=VSCODE, check=True)
            version = json.loads((manifests / "package.json").read_bytes())["version"]
            self.assertEqual(version, "1.2.3")
            packages = root / "packages"
            packages.mkdir()
            names = build._filenames()
            self.assertEqual(names, ("sarga-ide-plugin-1.2.3-rc.2.vsix", "sarga-ide-plugin-intellij-1.2.3-rc.2.zip"))
            for name in names:
                with ZipFile(packages / name, "w") as archive:
                    archive.writestr("fixture.txt", "Editor packaging receipt fixture")
            record = build._receipt(packages, build.bundle())
            self.assertEqual(record["manifestVersions"], {"vscode": version, "intellij": "1.2.3-rc.2"})
            self.assertEqual(record["sargaSource"], bundle.source_revision)
            self.assertEqual(record["catalogueDigest"], bundle.content_digest)
