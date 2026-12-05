package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkArtefactIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    fun boundsThePreviewOfTheInstalledGradlePluginArchive() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val version = value(providers.project.capabilities(target)).revision
            val installed =
                Path
                    .of(System.getenv("SARGA_HOME"))
                    .resolve("build-support/maven/aurora/dreamiverse/sarga/sarga-gradle-plugin")
                    .resolve(version)
                    .resolve("sarga-gradle-plugin-$version.jar")
            val saved = Files.copy(installed, project.root.resolve(installed.fileName))
            val archive = reference(saved, target, "jar")
            val view = value(providers.artefacts.open(archive))
            val entries = checkNotNull(view.representation).lines()

            JarFile(installed.toFile()).use { jar ->
                val actual = jar.entries().asSequence().filterNot { it.isDirectory }
                assertEquals(actual.take(PREVIEW_ENTRIES).map { it.name }.toList(), entries)
                assertTrue(jar.size() > PREVIEW_ENTRIES)
            }
            assertEquals("artefact.preview-truncated", view.diagnostics.single().code)
            assertEquals("warning", view.diagnostics.single().severity)
            assertEquals("artefact.location", failure(providers.artefacts.open(archive.copy(uri = installed.toUri()))))
        }
    }

    @Test
    fun verifiesSavedMetadataAndRejectsReferencesOutsideTheSelectedWorkspaceRevision() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val declaration = project.root.resolve("sarga.build.json")
        val selected = reference(declaration, target, "json")
        val stale = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
        SargaSdkAdapter().use { adapter ->
            val artefacts = value(adapter.bind(target)).artefacts
            val view = value(artefacts.open(selected))
            assertEquals(selected, view.ref)
            assertEquals(Files.size(declaration).toString(), view.metadata["bytes"])
            assertEquals(selected.identity, view.metadata["sha256"])
            assertNull(view.representation)
            assertEquals("artefact.workspace", failure(artefacts.open(selected.copy(target = stale))))
            assertEquals("artefact.workspace", failure(artefacts.open(selected.copy(target = null))))
            assertEquals("artefact.workspace", failure(artefacts.browse(ArtefactQuery(stale, null, null, null))))

            val remote = selected.copy(uri = URI.create("https://example.invalid/sarga.build.json"))
            assertEquals("artefact.location", failure(artefacts.open(remote)))
            val unqualified = selected.copy(uri = URI.create("file:relative-archive"))
            assertEquals("artefact.location", failure(artefacts.open(unqualified)))
            assertEquals("artefact.location", failure(artefacts.open(selected.copy(uri = project.root.toUri()))))
        }
    }

    @Test
    fun discardsTheArchivePreviewWhenAnotherBuildReplacesTheSelectedFileDuringRead() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val archive = largeSdkWrapperArchive(project.root, target)
        val selected = Path.of(archive.uri)
        val wrapper = project.root.resolve("gradle/wrapper/gradle-wrapper.jar")
        val replacement = Files.copy(wrapper, project.root.resolve("new-build.jar"))

        SargaSdkAdapter().use { adapter ->
            val artefacts = value(adapter.bind(target)).artefacts
            val read = FutureTask { artefacts.open(archive) }
            val reader = Thread.ofPlatform().start(read)
            awaitSdkDigestRead(reader, "SdkArtefactProvider", "openSavedFile")
            Files.move(replacement, selected, ATOMIC_MOVE)
            assertEquals("artefact.modified", failure(read.get(SDK_CONCURRENT_TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)))

            val current = reference(selected, target, "jar")
            val view = value(artefacts.open(current))
            assertTrue(checkNotNull(view.representation).contains("org/gradle/wrapper/GradleWrapperMain.class"))
            assertEquals(Files.size(wrapper).toString(), view.metadata["bytes"])
        }
    }

    @Test
    fun preservesCancellationWhenAnInterruptedEditorReadsASavedArtefact() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val declaration = project.root.resolve("sarga.build.json")
        val selected = reference(declaration, target, "json")
        SargaSdkAdapter().use { adapter ->
            val artefacts = value(adapter.bind(target)).artefacts
            val request =
                FutureTask {
                    Thread.currentThread().interrupt()
                    val reply = artefacts.open(selected)
                    reply to Thread.currentThread().isInterrupted
                }
            Thread.startVirtualThread(request)
            val (reply, interrupted) = request.get(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals("sdk.cancelled", failure(reply))
            assertTrue(interrupted)
            val recovered = value(artefacts.open(selected))
            assertEquals(selected.identity, recovered.metadata["sha256"])
        }
    }

    private fun reference(
        file: Path,
        target: TargetRef,
        format: String,
    ): ArtefactRef {
        val bytes = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
        return ArtefactRef(file.toUri(), format, HexFormat.of().formatHex(bytes), target, null, null)
    }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val PREVIEW_ENTRIES = 200
        const val IO_TIMEOUT_SECONDS = 10L
    }
}

internal fun largeSdkWrapperArchive(
    root: Path,
    target: TargetRef,
): ArtefactRef {
    val wrapper = root.resolve("gradle/wrapper/gradle-wrapper.jar")
    val archive = root.resolve("previous-build.jar")
    // A ZIP allows a leading stub. Keep a large archive sparse while preserving the SDK's real wrapper entries.
    Files.newByteChannel(archive, CREATE_NEW, WRITE).use { channel ->
        channel.position(SPARSE_ARCHIVE_PREFIX_BYTES)
        Files.copy(wrapper, Channels.newOutputStream(channel))
    }
    return ArtefactRef(archive.toUri(), "jar", sdkFixtureDigest(archive), target, null, null)
}

private const val SPARSE_ARCHIVE_PREFIX_BYTES = 256L * 1024 * 1024
