package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class PresentationInstallationTest {
    @TempDir
    lateinit var temp: Path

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

    private fun workspace(): WorkspaceRef = Files.createDirectory(temp.resolve("workspace")).let {
        WorkspaceRef("course", it.toUri(), 1)
    }

    private fun store(): Path = temp.resolve("presentation")

    private fun installer(): PresentationInstallation =
        PresentationInstallation(mapOf("SARGA_PRESENTATION_HOME" to store().toString()), temp, "linux-x64")

    private fun selection(pin: PresentationSelection) = mapOf(
        "schemaVersion" to 1, "pluginId" to "aurora.dreamiverse.sarga.presentation",
        "version" to pin.version, "manifestSha256" to pin.manifestDigest,
    )

    private fun provision(version: String): PresentationSelection {
        val host = "linux-x64"
        val names = listOf("core", "adapters", "contracts").associate { module ->
            "application/lib/sarga-presentation-$module-$version.jar" to "$module:$version".encodeToByteArray()
        }
        val manifest = sdkIdeJson.writeValueAsBytes(mapOf(
            "schemaVersion" to 1, "kind" to "presentation-bundle", "pluginId" to "aurora.dreamiverse.sarga.presentation",
            "version" to version, "javaMajor" to 21, "publisherFingerprint" to "A".repeat(40),
            "hosts" to mapOf(host to emptyMap<String, String>()),
            "files" to names.mapKeys { "hosts/$host/${it.key}" }.mapValues { pin(it.value) },
        ))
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
