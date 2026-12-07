from collections import defaultdict
from dataclasses import dataclass
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path, PurePosixPath
import re
from xml.etree import ElementTree
from zipfile import ZipFile

from sarga_ci.release.catalogue import CatalogueBundle, DIALECTS
from sarga_ci.release.packages import EditorPackageBuild, RECORD
from sarga_ci.security.inventory import Component


SERVERS = ("language-server", "debug-protocol")
INTELLIJ_ID = "aurora.dreamiverse.sarga.ide"
VSCODE_ID = "auroradreamiverse.sarga-ide-plugin"


@dataclass(frozen=True)
class PackagedLibraries:
    implementation: Path
    version: str

    def inspect(self, vscode: ZipFile, intellij: ZipFile, presentation: set[str]) -> dict[Component, set[str]]:
        inventory = defaultdict(set)
        maven = self._verified_jars()
        authored = self._authored_jars()
        for editor, archive in (("vscode", vscode), ("intellij", intellij)):
            for name in archive.namelist():
                leaf = PurePosixPath(name).name
                if not leaf.endswith(".jar") or leaf in authored:
                    continue
                if name in presentation and (leaf == "jrt-fs.jar" or re.fullmatch(
                        r"sarga-presentation-(adapters|contracts|core|gradle-plugin)-[\w.+-]+\.jar", leaf)):
                    continue
                digest = sha256(archive.read(name)).hexdigest()
                component = maven.get((leaf, digest))
                if component is None:
                    raise ValueError(f"{editor} package contains an unverified JVM library: {name}")
                inventory[component].add(f"{editor}:{name}")

        lock = self.implementation / "sarga-ide-plugin/adapter/vscode/package-lock.json"
        packages = json.loads(lock.read_bytes())["packages"]
        actual = set()
        for path in vscode.namelist():
            if not path.startswith("extension/node_modules/") or not path.endswith("/package.json"):
                continue
            location = path.removeprefix("extension/").removesuffix("/package.json")
            package_path = location.rsplit("node_modules/", 1)[-1]
            if re.fullmatch(r"(?:@[^/]+/)?[^/]+", package_path) is None:
                continue
            expected = packages.get(location)
            manifest = json.loads(vscode.read(path))
            if expected is None or expected.get("dev") or manifest["version"] != expected["version"]:
                raise ValueError(f"VS Code package contains an unlocked npm library: {location}")
            full_name = expected.get("name", package_path)
            if manifest["name"] != full_name:
                raise ValueError(f"VS Code npm library has a different identity: {location}")
            namespace, _, leaf = full_name.rpartition("/")
            inventory[Component("npm", namespace, leaf, manifest["version"])].add(f"vscode:{location}")
            actual.add(location)
        required = {name for name, metadata in packages.items() if name and
                    not any(metadata.get(flag) for flag in ("dev", "optional", "devOptional"))}
        if required - actual:
            raise ValueError(f"VS Code package is missing locked runtime libraries: {sorted(required - actual)}")
        return inventory

    def _authored_jars(self) -> set[str]:
        settings = (self.implementation / "settings.gradle.kts").read_text(encoding="utf-8")
        modules = re.findall(r'^    "([\w.-]+)" to "[^"]+",$', settings, flags=re.MULTILINE)
        return {*(f"{module}.jar" for module in modules), f"adapter.intellij-{self.version}.jar"}

    def _verified_jars(self) -> dict[tuple[str, str], Component]:
        metadata = self.implementation / "gradle/verification-metadata.xml"
        result = {}
        for node in ElementTree.parse(metadata).iterfind(".//{*}component"):
            component = Component("maven", node.attrib["group"], node.attrib["name"], node.attrib["version"])
            for artifact in node.findall("{*}artifact"):
                name = artifact.attrib["name"]
                if name.endswith(".jar"):
                    for digest in artifact.findall("{*}sha256"):
                        result[name, digest.attrib["value"]] = component
        return result


@dataclass(frozen=True)
class PackageInspection:
    build: EditorPackageBuild

    def verify(self, directory: Path, evidence: Path) -> set[str]:
        receipt = self.build.verify_receipt(directory)
        bundle = self.build.bundle() if self.build.candidate else CatalogueBundle.at_commit(self.build.history, self.build.commit)
        paths = receipt["packages"]
        with (ZipFile(directory / paths["vscode"]["file"]) as vscode,
              ZipFile(directory / paths["intellij"]["file"]) as intellij):
            self._assert_unique(vscode)
            self._assert_unique(intellij)
            self._inspect_vscode(vscode, bundle)
            root = self._inspect_intellij(intellij, bundle)
            presentation = set()
            if self.build.presentation:
                presentation.update(self.build.presentation.verify_archive(vscode, "extension", vscode=True))
                presentation.update(self.build.presentation.verify_archive(intellij, root, vscode=False))
            for server in SERVERS:
                vscode_files = self._inspect_server(vscode, "extension", server, bundle)
                intellij_files = self._inspect_server(intellij, root, server, bundle)
                if vscode_files != intellij_files:
                    raise ValueError(f"Packaged {server} libraries differ between editors")
            inventory = PackagedLibraries(self.build.history.repository / "implementation", self.build.version)
            components = inventory.inspect(vscode, intellij, presentation)

        evidence.mkdir(parents=True, exist_ok=True)
        (evidence / RECORD).write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
        (evidence / "packaged.cdx.json").write_text(json.dumps({
            "bomFormat": "CycloneDX",
            "specVersion": "1.6",
            "version": 1,
            "metadata": {"component": {"type": "application", "name": "sarga-ide-plugin",
                                        "version": self.build.version}},
            "components": [component.json(components[component]) for component in sorted(components)],
        }, indent=2) + "\n", encoding="utf-8")
        return {item.purl() for item in components}

    def _assert_unique(self, archive: ZipFile) -> None:
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise ValueError("An editor package contains duplicate archive entries")

    def _inspect_vscode(self, archive: ZipFile, bundle: CatalogueBundle) -> None:
        manifest = json.loads(archive.read("extension/package.json"))
        identity = ElementTree.fromstring(archive.read("extension.vsixmanifest")).find(".//{*}Identity")
        if (f"{manifest['publisher']}.{manifest['name']}" != VSCODE_ID
                or manifest["version"] != self.build.vscode_version or identity is None
                or identity.get("Version") != self.build.vscode_version
                or identity.get("Id") != manifest["name"] or identity.get("Publisher") != manifest["publisher"]):
            raise ValueError("VS Code package ID or version differs from the release")
        if self.build.presentation and identity.get("TargetPlatform") != "darwin-arm64":
            raise ValueError("The Presentation VSIX must target darwin-arm64")
        self._inspect_grammars(archive, "extension/", bundle)

    def _inspect_intellij(self, archive: ZipFile, bundle: CatalogueBundle) -> str:
        leaf = f"lib/adapter.intellij-{self.build.version}.jar"
        jars = [name for name in archive.namelist() if name.endswith(f"/{leaf}") and name.count("/") == 2]
        if len(jars) != 1:
            raise ValueError("IntelliJ package must contain the planned plugin JAR")
        with ZipFile(BytesIO(archive.read(jars[0]))) as jar:
            self._assert_unique(jar)
            descriptor = ElementTree.fromstring(jar.read("META-INF/plugin.xml"))
            if descriptor.findtext("id") != INTELLIJ_ID or descriptor.findtext("version") != self.build.version:
                raise ValueError("IntelliJ package ID or version differs from the release")
            if self.build.candidate:
                supported = descriptor.find("idea-version")
                if supported is None or supported.get("since-build") != "261.26222.65" or supported.get("until-build"):
                    raise ValueError("IntelliJ candidate must declare the supported minimum without an upper bound")
            self._inspect_grammars(jar, "", bundle)
        return jars[0].partition("/")[0]

    def _inspect_grammars(self, archive: ZipFile, root: str, bundle: CatalogueBundle) -> None:
        for dialect in DIALECTS:
            expected = json.loads(bundle.files[f"catalogue-{dialect}.json"])["highlighting"]["grammar"]
            name = f"{root}syntaxes/sarga-{dialect}.tmLanguage.json"
            if json.loads(archive.read(name)) != expected:
                raise ValueError(f"Packaged {dialect} grammar differs from the catalogue")

    def _inspect_server(self, archive: ZipFile, root: str, name: str, bundle: CatalogueBundle) -> dict[str, str]:
        prefix = f"{root}/servers/{name}/lib/"
        branch = {path.removeprefix(prefix): archive.read(path)
                  for path in archive.namelist() if path.startswith(prefix) and path.endswith(".jar")}
        if f"adapter.{name}.jar" not in branch:
            raise ValueError(f"Editor package lacks the {name} application")
        if name == "language-server":
            with ZipFile(BytesIO(branch["authoring.completion.jar"])) as completion:
                self._assert_unique(completion)
                for filename, contents in bundle.files.items():
                    if completion.read(f"catalogue/{filename}") != contents:
                        raise ValueError(f"Packaged language server contains a different {filename}")
        return {filename: sha256(content).hexdigest() for filename, content in branch.items()}
