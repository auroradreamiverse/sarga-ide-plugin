package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class PresentationInstallationTest {
    @TempDir
    lateinit var temp: Path

    @ParameterizedTest
    @CsvSource(
        "Mac OS X,aarch64,macos-arm64",
        "macOS,ARM64,macos-arm64",
        "Windows 11,amd64,windows-x64",
        "Windows Server 2025,X86_64,windows-x64",
        "Linux,amd64,linux-x64",
        "LINUX,x86_64,linux-x64",
    )
    fun usesThePackageForTheActualJvmHost(
        os: String,
        architecture: String,
        expected: String,
    ) {
        assertEquals(expected, PresentationInstallation.presentationPlatform(os, architecture))
    }

    @ParameterizedTest
    @CsvSource("Mac OS X,x86_64", "Windows 11,aarch64", "Linux,arm64", "FreeBSD,amd64")
    fun refusesHostsWithoutAnAdmittedPresentationPackage(os: String, architecture: String) {
        val failure = assertThrows<IllegalArgumentException> { PresentationInstallation.presentationPlatform(os, architecture) }
        assertEquals("Presentation is unavailable on this host.", failure.message)
    }

    @Test
    fun keepsOnlyReviewedLibraryJarsOnTheClasspathWhileVerifyingOtherApplicationFiles() {
        val extras =
            mapOf(
                "application/lib/audio-codec.jar" to "audio-codec".encodeToByteArray(),
                "application/lib/LICENSE.txt" to "licensed codec".encodeToByteArray(),
                "application/tools/ffmpeg" to "publisher supplied binary".encodeToByteArray(),
            )
        val pin = provision("1.2.0", applicationFiles = extras)
        val release = installer().discover(pin).presentationValue()
        assertEquals(
            listOf(
                "sarga-presentation-core-1.2.0.jar",
                "sarga-presentation-adapters-1.2.0.jar",
                "sarga-presentation-contracts-1.2.0.jar",
                "audio-codec.jar",
            ),
            release.jars.map { it.fileName.toString() },
        )
        val root = store().resolve("releases/${pin.version}/${pin.manifestDigest}")
        val tool = root.resolve("application/tools/ffmpeg")
        Files.writeString(tool, "different binary")
        val failure = assertThrows<IllegalArgumentException> { installer().discover(pin) }
        assertEquals("The retained Presentation file differs from its manifest: ffmpeg.", failure.message)
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX, OS.MAC)
    @ValueSource(strings = ["release directory", "application jar", "receipt file"])
    fun rejectsReplacementsThatAliasAnOtherwiseIdenticalInstallation(location: String) {
        val pin = provision("1.2.0")
        val root = store().resolve("releases/${pin.version}/${pin.manifestDigest}")
        val selected =
            when (location) {
                "application jar" -> root.resolve("application/lib/sarga-presentation-core-1.2.0.jar")
                "receipt file" -> root.resolve("presentation-install.json")
                else -> root.parent
            }
        val moved = Files.move(selected, selected.resolveSibling("archived-" + selected.fileName))
        Files.createSymbolicLink(selected, moved)
        if (location == "receipt file") {
            val result = assertInstanceOf(Result.Failure::class.java, installer().discover(pin))
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", result.diagnostics.single().code)
        } else {
            val failure = assertThrows<IllegalArgumentException> { installer().discover(pin) }
            val message =
                if (location == "application jar") {
                    "The retained Presentation file differs from its manifest: sarga-presentation-core-1.2.0.jar."
                } else {
                    "The retained Presentation release must be a canonical directory."
                }
            assertEquals(message, failure.message)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "linux-x64,XDG_DATA_HOME,.local/share/sarga/presentation",
        "windows-x64,LOCALAPPDATA,AppData/Local/Sarga/Presentation",
    )
    fun usesTheHostStoreWhenEnvironmentOverridesAreBlank(
        platform: String,
        dataVariable: String,
        relative: String,
    ) {
        val selected = PresentationSelection("1.2.0", "b".repeat(64))
        val default = temp.toRealPath().resolve(relative)
        write(default.resolve("active.json"), selection(selected))
        val environment = mapOf("SARGA_PRESENTATION_HOME" to " ", dataVariable to " ")
        val installer = PresentationInstallation(environment, temp.toRealPath(), platform)

        assertEquals(selected, installer.selection(workspace()).presentationValue())
    }

    @Test
    fun loadsOnlyTheLockedReleaseEvenWhenAnotherReleaseIsActive() {
        val active = provision("1.2.0")
        val locked = provision("1.1.0")
        val workspace = workspace()
        write(store().resolve("active.json"), selection(active))
        write(Path.of(workspace.root).resolve("gradle/presentation.lock.json"), selection(locked))
        val installer = installer()
        val pin = installer.selection(workspace).presentationValue()
        val release = installer.discover(pin).presentationValue()
        assertEquals(locked, pin)
        assertEquals(locked, release.selection)
        assertEquals("sarga-presentation-core-1.1.0.jar", release.jars.first().fileName.toString())
        assertEquals("aurora.dreamiverse.sarga.presentation.core.host.PresentationMain",
            release.command(listOf("ide", "request", "--session", "local"))[3])
    }

    @Test
    fun discoversActivePresentationWithoutLaunchingGradleInTheWorkspace() {
        val active = provision("1.2.0")
        val workspace = workspace()
        write(store().resolve("active.json"), selection(active))
        assertEquals(active, installer().selection(workspace).presentationValue())
    }

    @Test
    fun reportsTheLockedPresentationReleaseUntilItsInstallReceiptIsRemoved() {
        val active = provision("1.2.0")
        val locked = provision("1.1.0")
        val project = workspace()
        val activePin = store().resolve("active.json")
        write(activePin, selection(active))
        val lock = Path.of(project.root).resolve("gradle/presentation.lock.json")
        write(lock, selection(locked))
        val receipt = store().resolve("releases/${locked.version}/${locked.manifestDigest}/presentation-install.json")

        PresentationBindings(installer()).use { binding ->
            val available = binding.inspect(project).presentationValue()
            assertEquals(locked.version, available.version)
            assertEquals(locked.manifestDigest, available.manifestDigest)
            assertEquals(true, available.available)

            Files.delete(receipt)
            assertEquals(available.copy(available = false), binding.inspect(project).presentationValue())

            Files.delete(lock)
            val fallback = binding.inspect(project).presentationValue()
            assertEquals(active.version, fallback.version)
            assertEquals(active.manifestDigest, fallback.manifestDigest)
            assertEquals(true, fallback.available)

            Files.delete(activePin)
            val unselected = assertInstanceOf(Result.Failure::class.java, binding.inspect(project))
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", unselected.diagnostics.single().code)
        }
    }

    @Test
    fun refusesToSubstituteAnActiveReleaseForAMissingWorkspacePin() {
        val active = provision("1.2.0")
        val missing = PresentationSelection("1.1.0", "b".repeat(64))
        val workspace = workspace()
        write(store().resolve("active.json"), selection(active))
        write(Path.of(workspace.root).resolve("gradle/presentation.lock.json"), selection(missing))
        val installer = installer()
        val pin = installer.selection(workspace).presentationValue()
        val result = assertInstanceOf(Result.Failure::class.java, installer.discover(pin))
        assertEquals("PRESENTATION_PIN_NOT_INSTALLED", result.diagnostics.single().code)
    }

    @Test
    fun rejectsAnApplicationFileChangedAfterInstallation() {
        val pin = provision("1.2.0")
        val core = store().resolve("releases/${pin.version}/${pin.manifestDigest}/application/lib/sarga-presentation-core-${pin.version}.jar")
        Files.writeString(core, "changed artifact")
        assertThrows<IllegalArgumentException> { installer().discover(pin) }
    }

    @Test
    fun rejectsTraversalAndDuplicateFieldsInTheWorkspaceLock() {
        val workspace = workspace()
        val path = Path.of(workspace.root).resolve("gradle/presentation.lock.json")
        write(path, selection(PresentationSelection("1.2.0/../../other", "a".repeat(64))))
        assertThrows<IllegalArgumentException> { installer().selection(workspace) }
        Files.writeString(path, """{"schemaVersion":1,"version":"1.0.0","version":"2.0.0"}""")
        assertThrows<com.fasterxml.jackson.core.JsonProcessingException> { installer().selection(workspace) }
    }

    @Test
    fun reportsAnUninstalledPresentationWhenTheWorkspaceAndStoreHaveNoSelection() {
        val result = assertInstanceOf(Result.Failure::class.java, installer().selection(workspace()))
        assertEquals("PRESENTATION_PIN_NOT_INSTALLED", result.diagnostics.single().code)
    }

    @Test
    fun rejectsAnInstalledReleaseWithoutItsPublisherMaterial() {
        val pin = provision("1.2.0")
        val release = store().resolve("releases/${pin.version}/${pin.manifestDigest}")
        val publisher = release.resolve("presentation-publisher.asc")
        val original = Files.readAllBytes(publisher)

        Files.delete(publisher)
        assertThrows<IllegalArgumentException> { installer().discover(pin) }
        Files.write(publisher, original.reversedArray())
        assertThrows<IllegalArgumentException> { installer().discover(pin) }
        Files.write(publisher, original)
        assertEquals(pin, installer().discover(pin).presentationValue().selection)
    }

    @Test
    fun rejectsAReceiptThatDoesNotPinTheSignedManifestFiles() {
        val pin = provision("1.2.0")
        val release = store().resolve("releases/${pin.version}/${pin.manifestDigest}")
        val receipt = release.resolve("presentation-install.json")
        val inventory = sdkIdeJson.readTree(receipt.toFile()) as ObjectNode
        (inventory.path("files") as ObjectNode).remove("presentation-manifest.sig")
        write(receipt, inventory)

        val failure = assertThrows<IllegalArgumentException> { installer().discover(pin) }
        assertEquals("The Presentation inventory has no valid file pin for presentation-manifest.sig.", failure.message)
    }

    @Test
    fun rejectsAnOversizedOrLinkedWorkspaceLock() {
        val pin = provision("1.2.0")
        val active = store().resolve("active.json")
        write(active, selection(pin))
        val workspace = workspace()
        val lock = Files.createDirectories(Path.of(workspace.root).resolve("gradle")).resolve("presentation.lock.json")
        Files.writeString(lock, " ".repeat(16_385))
        assertThrows<IllegalArgumentException> { installer().selection(workspace) }
        Files.delete(lock)
        Files.createSymbolicLink(lock, active)
        assertThrows<IllegalArgumentException> { installer().selection(workspace) }
    }

    @ParameterizedTest
    @CsvSource(
        "macos-arm64,Library/Application Support/Sarga/Presentation",
        "linux-x64,.local/share/sarga/presentation",
        "windows-x64,AppData/Local/Sarga/Presentation",
    )
    fun readsTheActivePinFromTheDefaultHostStore(
        host: String,
        relative: String,
    ) {
        val home = temp.toRealPath()
        val active = PresentationSelection("1.2.0", "a".repeat(64))
        write(home.resolve(relative).resolve("active.json"), selection(active))

        val installation = PresentationInstallation(emptyMap(), home, host)
        assertEquals(active, installation.selection(workspace()).presentationValue())
    }

    @ParameterizedTest
    @CsvSource(
        "linux-x64,XDG_DATA_HOME,sarga/presentation",
        "windows-x64,LOCALAPPDATA,Sarga/Presentation",
    )
    fun respectsTheHostDataDirectory(
        host: String,
        variable: String,
        relative: String,
    ) {
        val data = temp.toRealPath().resolve("editor-data")
        val active = PresentationSelection("1.2.0", "b".repeat(64))
        write(data.resolve(relative).resolve("active.json"), selection(active))

        val installation = PresentationInstallation(mapOf(variable to data.toString()), temp, host)
        assertEquals(active, installation.selection(workspace()).presentationValue())
    }

    @ParameterizedTest
    @ValueSource(strings = ["relative/store", "workspace/../stores"])
    fun requiresAnExplicitStoreToBeAbsoluteAndCanonical(relative: String) {
        val path = if (".." in relative) temp.toRealPath().resolve(relative).toString() else relative
        val installation = PresentationInstallation(mapOf("SARGA_PRESENTATION_HOME" to path), temp, "linux-x64")

        val failure = assertThrows<IllegalArgumentException> { installation.selection(workspace()) }

        assertEquals("The Presentation store must be absolute and canonical.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["schemaVersion", "pluginId", "version", "manifestSha256", "extra"])
    fun rejectsInvalidLockFieldsBeforeTryingTheActiveStore(field: String) {
        val active = PresentationSelection("1.2.0", "a".repeat(64))
        write(store().resolve("active.json"), selection(active))
        val project = workspace()
        val lock = Path.of(project.root).resolve("gradle/presentation.lock.json")
        val invalid = selection(active).toMutableMap()
        invalid[field] =
            when (field) {
                "schemaVersion" -> 0
                "pluginId" -> "other.plugin"
                "version" -> ""
                "manifestSha256" -> "ABC"
                else -> true
            }
        write(lock, invalid)

        assertThrows<IllegalArgumentException> { installer().selection(project) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["schemaVersion", "version", "manifestSha256", "host", "publisherFingerprint", "files"])
    fun rejectsAReceiptForADifferentReleaseOrHost(field: String) {
        val pin = provision("1.2.0")
        val receipt = store().resolve("releases/${pin.version}/${pin.manifestDigest}/presentation-install.json")
        val invalid = sdkIdeJson.readTree(receipt.toFile()) as ObjectNode
        when (field) {
            "schemaVersion" -> invalid.put(field, 2)
            "files" -> invalid.putArray(field)
            else -> invalid.put(field, "different")
        }
        write(receipt, invalid)

        assertThrows<IllegalArgumentException> { installer().discover(pin) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["core", "adapters", "contracts"])
    fun rejectsAnApplicationMissingEachRequiredModule(module: String) {
        val pin = provision("1.2.0", omitted = module)

        val failure = assertThrows<IllegalArgumentException> { installer().discover(pin) }

        assertEquals("The retained Presentation application is incomplete.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(ints = [17, 100])
    fun rejectsAnIncompatibleJavaMajor(javaMajor: Int) {
        val pin = provision("1.2.0", javaMajor = javaMajor)

        val failure = assertThrows<IllegalArgumentException> { installer().discover(pin) }

        assertEquals("The Presentation manifest must declare a compatible Java runtime.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "schemaVersion", "kind", "pluginId", "version",
            "publisherFingerprint", "javaMajor", "hosts", "files",
        ],
    )
    fun rejectsManifestFieldsThatConflictWithTheRetainedInstallation(field: String) {
        val value =
            when (field) {
                "schemaVersion" -> 2
                "javaMajor" -> "21"
                "hosts", "files" -> emptyList<String>()
                else -> "different"
            }
        val pin = provision("1.2.0", manifestFields = mapOf(field to value))

        assertThrows<IllegalArgumentException> { installer().discover(pin) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["size as text", "size changed", "missing digest", "different digest"])
    fun verifiesEachSignedInputPinBeforeReadingTheManifest(change: String) {
        val pin = provision("1.2.0")
        val receipt = store().resolve("releases/${pin.version}/${pin.manifestDigest}/presentation-install.json")
        val inventory = sdkIdeJson.readTree(receipt.toFile()) as ObjectNode
        val signature = inventory.path("files").path("presentation-manifest.sig") as ObjectNode
        when (change) {
            "size as text" -> signature.put("size", signature.path("size").asText())
            "size changed" -> signature.put("size", signature.path("size").asLong() + 1)
            "missing digest" -> signature.remove("sha256")
            else -> signature.put("sha256", "0".repeat(64))
        }
        write(receipt, inventory)

        val failure = assertThrows<IllegalArgumentException> { installer().discover(pin) }

        val expected =
            when (change) {
                "size as text" -> "The Presentation inventory has no valid file pin for presentation-manifest.sig."
                "missing digest" -> "The Presentation record is missing sha256."
                else -> "The retained Presentation file differs from its manifest: presentation-manifest.sig."
            }
        assertEquals(expected, failure.message)
    }

    @Test
    fun rejectsAnApplicationPinThatDisagreesWithTheSignedManifest() {
        val pin = provision("1.2.0")
        val receipt = store().resolve("releases/${pin.version}/${pin.manifestDigest}/presentation-install.json")
        val inventory = sdkIdeJson.readTree(receipt.toFile()) as ObjectNode
        val application =
            inventory
                .path(
                    "files",
                ).path("application/lib/sarga-presentation-core-1.2.0.jar") as ObjectNode
        application.put("size", application.path("size").asLong() + 1)
        write(receipt, inventory)

        val failure = assertThrows<IllegalArgumentException> { installer().discover(pin) }
        assertEquals("The Presentation application inventory changed.", failure.message)
    }

    @Test
    fun rejectsAChangedManifestEvenWhenTheReceiptClaimsItsNewBytes() {
        val pin = provision("1.2.0")
        val release = store().resolve("releases/${pin.version}/${pin.manifestDigest}")
        val manifest = release.resolve("presentation-manifest.json")
        val receipt = release.resolve("presentation-install.json")
        val inventory = sdkIdeJson.readTree(receipt.toFile()) as ObjectNode
        val edited = Files.readString(manifest) + "\n"
        Files.writeString(manifest, edited)
        val files = inventory.path("files") as ObjectNode
        files.set<ObjectNode>("presentation-manifest.json", sdkIdeJson.valueToTree(pin(edited.encodeToByteArray())))
        write(receipt, inventory)

        val failure = assertThrows<IllegalArgumentException> { installer().discover(pin) }
        assertEquals("The installed manifest does not match the selected release.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "null", "[]", "false"])
    fun requiresAWorkspaceLockToContainOneJsonObject(text: String) {
        val project = workspace()
        val directory = Files.createDirectories(Path.of(project.root).resolve("gradle"))
        Files.writeString(directory.resolve("presentation.lock.json"), text)

        assertThrows<IllegalArgumentException> { installer().selection(project) }
    }

    @Test
    fun reportsThePinnedBundleAsUnavailableWhenItsInstallReceiptIsRemoved() {
        val pin = provision("1.2.0")
        Files.delete(store().resolve("releases/${pin.version}/${pin.manifestDigest}/presentation-install.json"))

        val result = assertInstanceOf(Result.Failure::class.java, installer().discover(pin))
        assertEquals("PRESENTATION_PIN_NOT_INSTALLED", result.diagnostics.single().code)
    }

    private fun workspace(): WorkspaceRef = Files.createDirectory(temp.resolve("workspace")).let {
        WorkspaceRef("course", it.toUri(), 1)
    }

    private fun store(): Path = temp.toRealPath().resolve("presentation")

    private fun installer(): PresentationInstallation =
        PresentationInstallation(mapOf("SARGA_PRESENTATION_HOME" to store().toString()), temp, "linux-x64")

    private fun selection(pin: PresentationSelection) = mapOf(
        "schemaVersion" to 1, "pluginId" to "aurora.dreamiverse.sarga.presentation",
        "version" to pin.version, "manifestSha256" to pin.manifestDigest,
    )

    private fun provision(
        version: String,
        omitted: String? = null,
        javaMajor: Int = 21,
        manifestFields: Map<String, Any> = emptyMap(),
        applicationFiles: Map<String, ByteArray> = emptyMap(),
    ): PresentationSelection {
        val host = "linux-x64"
        val names =
            (listOf("core", "adapters", "contracts") - listOfNotNull(omitted)).associate { module ->
                "application/lib/sarga-presentation-$module-$version.jar" to "$module:$version".encodeToByteArray()
            } + applicationFiles
        val manifest =
            sdkIdeJson.writeValueAsBytes(
                mapOf(
                    "schemaVersion" to 1,
                    "kind" to "presentation-bundle",
                    "pluginId" to "aurora.dreamiverse.sarga.presentation",
                    "version" to version,
                    "javaMajor" to javaMajor,
                    "publisherFingerprint" to "A".repeat(40),
                    "hosts" to mapOf(host to emptyMap<String, String>()),
                    "files" to names.mapKeys { "hosts/$host/${it.key}" }.mapValues { pin(it.value) },
                ) + manifestFields,
            )
        val pin = PresentationSelection(version, digest(manifest))
        val root = store().resolve("releases/$version/${pin.manifestDigest}")
        val files = names + mapOf(
            "presentation-manifest.json" to manifest,
            "presentation-manifest.sig" to "admission signature".encodeToByteArray(),
            "presentation-publisher.asc" to "admitted publisher".encodeToByteArray(),
        )
        files.forEach { (name, bytes) ->
            val file = root.resolve(name)
            Files.createDirectories(file.parent)
            Files.write(file, bytes)
        }
        write(root.resolve("presentation-install.json"), mapOf(
            "schemaVersion" to 1, "version" to version, "manifestSha256" to pin.manifestDigest,
            "publisherFingerprint" to "A".repeat(40), "host" to host, "files" to files.mapValues { pin(it.value) },
        ))
        return pin
    }

    private fun write(path: Path, record: Any) {
        Files.createDirectories(path.parent)
        Files.write(path, sdkIdeJson.writeValueAsBytes(record))
    }

    private fun pin(bytes: ByteArray) = mapOf("size" to bytes.size, "sha256" to digest(bytes))

    private fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
