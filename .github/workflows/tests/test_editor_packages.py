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
from sarga_ci.release.presentation import MACHO_ARM64, PRESENTATION_HOST, PresentationPackageInput, sha256_file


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
            input_root = root / "presentation"
            runtime = input_root / "bundle"
            runtime.mkdir(parents=True)
            java = input_root / "java/bin/java"
            java.parent.mkdir(parents=True)
            java.write_bytes(MACHO_ARM64)
            fingerprint = "C" * 40
            (input_root / "input.json").write_text(json.dumps({
                "publisherFingerprint": fingerprint, "distributionDigest": "sha256:" + "3" * 64,
            }), encoding="utf-8")
            manifest = runtime / "presentation-manifest.json"
            manifest.write_text(json.dumps({
                "publisherFingerprint": fingerprint, "version": "1.0.0", "hosts": {PRESENTATION_HOST: {}},
            }), encoding="utf-8")
            publisher = runtime / "presentation-publisher.asc"
            publisher.write_text("test-only publisher bytes", encoding="utf-8")
            presentation = PresentationPackageInput(input_root)
            with self.assertRaisesRegex(ValueError, "requires the signed Presentation input"):
                EditorPackageBuild(self.git, self.root, "1.2.3-rc.2",
                                   bundle.content_digest, bundle.source_revision, catalogue).bundle()
            build = EditorPackageBuild(self.git, self.root, "1.2.3-rc.2",
                                       bundle.content_digest, bundle.source_revision, catalogue, presentation)
            manifests = root / "manifests"
            subprocess.run(["node", str(STAGE), str(manifests), build.vscode_version], cwd=VSCODE, check=True)
            version = json.loads((manifests / "package.json").read_bytes())["version"]
            self.assertEqual(version, "1.2.3")
            packages = root / "packages"
            packages.mkdir()
            names = build._filenames()
            self.assertEqual(names, ("sarga-ide-plugin-1.2.3-rc.2.vsix", "sarga-ide-plugin-intellij-1.2.3-rc.2.zip"))
            for name, prefix in zip(names, ("extension", "adapter.intellij"), strict=True):
                with ZipFile(packages / name, "w") as archive:
                    for entry in runtime.iterdir():
                        archive.write(entry, f"{prefix}/presentation/bundle/{entry.name}")
                    archive.writestr(f"{prefix}/presentation/trust.json", json.dumps({
                        "publisherFingerprint": fingerprint, "publisherKeySha256": sha256_file(publisher),
                    }))
                    if prefix == "extension":
                        archive.write(java, f"{prefix}/presentation-java/bin/java")
                with ZipFile(packages / name) as archive:
                    self.assertIn(f"{prefix}/presentation/bundle/{manifest.name}",
                                  presentation.verify_archive(archive, prefix, vscode=prefix == "extension"))
            record = build._receipt(packages, build.bundle())
            self.assertEqual(record["manifestVersions"], {"vscode": version, "intellij": "1.2.3-rc.2"})
            self.assertEqual(record["sargaSource"], bundle.source_revision)
            self.assertEqual(record["catalogueDigest"], bundle.content_digest)
            self.assertEqual(record["presentation"]["manifestSha256"], sha256_file(manifest))
            publisher.write_text("replacement publisher bytes", encoding="utf-8")
            with ZipFile(packages / names[1]) as archive:
                with self.assertRaisesRegex(ValueError, "Unverified Presentation entry"):
                    presentation.verify_archive(archive, "adapter.intellij", vscode=False)
