package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class StandalonePipelineServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun convertsOnlyTheReviewedActingPreviewDefinitionAndKeepsSavedEvidence() {
        SargaSdkAdapter().use { sdk ->
            val fixture = fixture(sdk)
            val output = Path.of(fixture.source.uri).resolveSibling("ActingPreview.sarga")
            val selected =
                PipelineConversionSelection(
                    workspace = fixture.workspace,
                    source = fixture.source,
                    format = PipelineSourceFormat.SARGA,
                    output = output.toUri(),
                )
            val approval =
                ActionGrant(
                    fixture.workspace,
                    PipelineConversionSelection.ACTION,
                    true,
                    selected.approvalFingerprint,
                    "Convert the saved Acting Preview to Sarga",
                )
            val otherOutput = output.resolveSibling("Other.sarga")
            val wrongOutput = selected.copy(output = otherOutput.toUri())
            assertEquals("pipeline.unapproved", failure(fixture.service.convertSource(wrongOutput, approval)))
            val untrusted = fixture.service.convertSource(selected, approval.copy(trusted = false))
            assertEquals("pipeline.unapproved", failure(untrusted))
            assertFalse(Files.exists(output))
            assertFalse(Files.exists(otherOutput))

            val converted = success(fixture.service.convertSource(selected, approval))
            assertEquals(output.toUri(), converted.uri)
            assertEquals(PipelineSourceFormat.SARGA.id, converted.format)
            assertEquals(digest(output), converted.identity)
            assertNull(converted.receiptId)
            assertTrue(Files.readString(output).contains("example.acting.preview"))
            assertEquals(fixture.source.contentDigest, digest(Path.of(fixture.source.uri)))

            Files.writeString(Path.of(fixture.source.uri), "\n", APPEND)
            assertEquals("pipeline.source-changed", failure(fixture.service.convertSource(selected, approval)))
            assertEquals(converted.identity, digest(output))
            assertFalse(Files.exists(root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun validatesTheSavedDefinitionThroughTheInstalledSdkCapability() {
        SargaSdkAdapter().use { sdk ->
            val fixture = fixture(sdk)
            val helpFile = root.resolve("sdk-help.txt")
            val probe =
                ProcessBuilder(checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")), "--help")
                    .redirectErrorStream(true)
                    .redirectOutput(helpFile.toFile())
                    .start()
            try {
                assertTrue(probe.waitFor(SDK_HELP_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertEquals(0, probe.exitValue())
            } finally {
                if (probe.isAlive) probe.destroyForcibly()
            }
            val help = Files.readString(helpFile)
            val result = fixture.service.validateSource(fixture.source)
            if (help.lineSequence().any { it.startsWith("  validate --pipeline ") }) {
                assertTrue(success(result).none { it.severity == "error" })
            } else {
                assertEquals("sdk.unsupported", failure(result))
            }
            assertEquals(fixture.source.contentDigest, digest(Path.of(fixture.source.uri)))
            assertFalse(Files.exists(root.resolve("build/sarga/ide")))
        }
    }

    private fun fixture(sdk: SargaSdkAdapter): Fixture {
        val project = root.toRealPath()
        val workspace = WorkspaceRef("acting-preview", project.toUri(), 1)
        val executable = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val starter =
            ScaffoldRequest(
                workspace = workspace,
                parent = project.toUri(),
                name = "preview-studio",
                kind = "project",
                sdk = executable,
                dialect = SourceDialect.KOTLIN,
                starter = "default",
                modules = emptyList(),
                capabilities = emptySet(),
                targets = emptyList(),
                wrapper = true,
            )
        val identity = success(sdk.prepareScaffold(starter)).single { it.relativePath == "sarga.build.json" }
        Files.write(project.resolve(identity.relativePath), identity.content.toByteArray())
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val authored = reference.resolve("examples/blender/acting/pipelines/preview.yaml")
        val source = Files.copy(authored, project.resolve("preview.yaml"))
        val service = PipelineService(success(sdk.pipelineSources(workspace, executable)))
        return Fixture(workspace, PipelineSourceSelection(source.toUri(), digest(source)), service)
    }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    private data class Fixture(
        val workspace: WorkspaceRef,
        val source: PipelineSourceSelection,
        val service: PipelineService,
    )

    private companion object {
        const val SDK_HELP_TIMEOUT_SECONDS = 30L
    }
}
