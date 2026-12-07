package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@Timeout(45)
class SdkLocalRunLifecycleIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsTheCompletedRunLogsAndRequiresFreshApprovalToRunAgain() {
        val target = InstalledSdkProject(root).initialize()
        val archive = previewArchive(target)
        val request = sdkLocalLaunchRequest(target).copy(build = archive)

        SargaSdkAdapter().use { sdk ->
            val approved = value(sdk.resolve(request))
            val operation = sdk.launch(approved, request.grant)
            val events = operation.events().use { it.toList() }
            val started = checkNotNull(events.single { it.stage == "process-started" }.snapshot)
            val completed = value(checkNotNull(events.last().terminal))
            val role = started.roles.single()

            assertEquals(approved, completed.launch)
            assertEquals(listOf(role), completed.roles)
            assertEquals(OperationPhase.COMPLETED, completed.phase)
            assertEquals(OperationPhase.COMPLETED, events.last().phase)
            assertTrue(completed.liveLogs.isEmpty())
            val logs = completed.logs.associateBy { Path.of(it.uri).fileName.toString() }
            assertEquals(setOf("stdout.log", "stderr.log"), logs.keys)
            val stdout = logs.getValue("stdout.log")
            assertTrue(Files.readString(Path.of(stdout.uri)).contains("Gallery preview completed"))
            assertEquals(artefactDigest(Path.of(stdout.uri)), stdout.identity)
            assertEquals(operation.id, stdout.producer)
            assertEquals(events.single { it.stage == "process-exited" }.outputs, completed.logs)
            assertFalse(Files.exists(Path.of(stdout.uri).resolveSibling("selected.jar")))

            val resumed = value(sdk.resumeInputs(role))
            assertEquals(request.copy(grant = request.grant.copy(trusted = false, confirmation = "")), resumed)
            assertEquals("sdk.run-inactive", failure(sdk.stop(role)))
            assertEquals("sdk.run-unknown", failure(sdk.resumeInputs(role.copy(id = "another-preview"))))
        }
    }

    @Test
    fun stopsOnlyTheSelectedProcessAndRetainsItsCancelledRunReceipt() {
        val target = InstalledSdkProject(root).initialize()
        val marker = Path.of(target.workspace.root).resolve("preview-ready.pid")
        val archive = previewArchive(target, marker)
        val request = sdkLocalLaunchRequest(target).copy(build = archive)

        SargaSdkAdapter().use { sdk ->
            val approved = value(sdk.resolve(request))
            val operation = sdk.launch(approved, request.grant)
            operation.events().use { stream ->
                val events = stream.iterator()
                val started = checkNotNull(events.asSequence().first { it.stage == "process-started" }.snapshot)
                val role = started.roles.single()
                val child = ProcessHandle.of(awaitReady(marker)).orElseThrow()
                assertTrue(child.isAlive)
                assertEquals("sdk.run-inactive", failure(sdk.stop(role.copy(id = "different-run"))))
                assertTrue(child.isAlive)
                assertEquals(archive, value(sdk.resumeInputs(role)).build)

                value(sdk.stop(role))

                val remaining = events.asSequence().toList()
                val stopped = checkNotNull(remaining.single { it.stage == "process-exited" }.snapshot)
                assertEquals(OperationPhase.CANCELLED, stopped.phase)
                assertEquals(listOf(role), stopped.roles)
                assertEquals(OperationPhase.CANCELLED, remaining.last().phase)
                assertEquals(SDK_CANCELLED_CODE, failure(checkNotNull(remaining.last().terminal)))
                assertFalse(child.onExit().get(5, TimeUnit.SECONDS).isAlive)
                assertEquals("sdk.run-inactive", failure(sdk.stop(role)))
                assertFalse(stopped.logs.isEmpty())
            }
        }
    }

    @Test
    fun rejectsMissingAndChangedArchivesAfterReviewWithoutStartingARun() {
        val target = InstalledSdkProject(root).initialize()
        val archive = previewArchive(target)
        val request = sdkLocalLaunchRequest(target).copy(build = archive)
        val file = Path.of(archive.uri)

        SargaSdkAdapter().use { sdk ->
            val reviewed = value(sdk.resolve(request))
            Files.writeString(file, "changed after launch review")
            val replaced = sdk.launch(reviewed, request.grant).events().use { it.toList() }
            assertEquals("sdk.stale-artefact", failure(checkNotNull(replaced.last().terminal)))
            assertTrue(replaced.none { it.stage == "process-started" || it.outputs.isNotEmpty() })
            Files.delete(file)
            val removed = sdk.launch(reviewed, request.grant).events().use { it.toList() }
            assertEquals("sdk.stale-artefact", failure(checkNotNull(removed.last().terminal)))
            assertTrue(removed.none { it.stage == "process-started" || it.outputs.isNotEmpty() })
        }
    }

    private fun awaitReady(marker: Path): Long =
        assertTimeoutPreemptively<Long>(Duration.ofSeconds(15)) {
            while (Files.notExists(marker)) Thread.sleep(20)
            Files.readString(marker).toLong()
        }

    private fun previewArchive(
        target: TargetRef,
        marker: Path? = null,
    ): ArtefactRef {
        val classes = Files.createDirectory(root.resolve("preview-fixture-classes"))
        val source = root.resolve("GalleryPreview.java")
        val waitForStop =
            marker
                ?.let { path ->
                    """
                    var ready = java.nio.file.Path.of(java.net.URI.create("${path.toUri().toASCIIString()}"));
                    var staging = ready.resolveSibling("preview-ready.tmp");
                    java.nio.file.Files.writeString(staging, Long.toString(ProcessHandle.current().pid()));
                    java.nio.file.Files.move(staging, ready, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    Thread.sleep(30000L);
                    """.trimIndent()
                }.orEmpty()
        Files.writeString(
            source,
            """
            public final class GalleryPreview {
                public static void main(String[] args) throws Exception {
                    System.out.println("Gallery preview completed");
                    $waitForStop
                }
            }
            """.trimIndent(),
        )
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
        assertEquals(0, compiler.run(null, null, null, "-d", classes.toString(), source.toString()))
        val manifest =
            Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                mainAttributes[Attributes.Name.MAIN_CLASS] = "GalleryPreview"
            }
        val archive = Path.of(target.workspace.root).resolve("gallery-preview.jar")
        JarOutputStream(Files.newOutputStream(archive), manifest).use { jar ->
            jar.putNextEntry(JarEntry("GalleryPreview.class"))
            Files.copy(classes.resolve("GalleryPreview.class"), jar)
            jar.closeEntry()
        }
        return ArtefactRef(archive.toUri(), "jar", artefactDigest(archive), target, null, null)
    }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}
