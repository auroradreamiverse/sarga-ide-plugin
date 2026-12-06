package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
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

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
class SdkPipelineSourceOperationsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun convertsSavedPreviewSourceWithoutARegisteredPipeline() {
        val project = InstalledSdkProject(root)
        val environment = project.initialize()
        val source = copyActingPipelinePreview(project.root).toRealPath()
        val input = PipelineSourceSelection(source.toUri(), digest(source))
        val output = source.resolveSibling("ActingPreview.sarga")
        val selected =
            PipelineConversionSelection(environment.workspace, input, PipelineSourceFormat.SARGA, output.toUri())
        val approval =
            ActionGrant(
                environment.workspace,
                PipelineConversionSelection.ACTION,
                true,
                selected.approvalFingerprint,
                "Convert acting preview to Sarga",
            )

        SargaSdkAdapter().use { adapter ->
            val sources = value(adapter.pipelineSources(environment.workspace, environment.sdk))
            val declined = sources.convertSource(selected, approval.copy(trusted = false))
            assertEquals("pipeline.unapproved", failure(declined))
            assertFalse(Files.exists(output))

            val converted = value(sources.convertSource(selected, approval))
            assertEquals(output.toUri(), converted.uri)
            assertEquals("sarga", converted.format)
            assertNull(converted.target)
            assertNull(converted.receiptId)
            assertEquals(digest(output), converted.identity)
            assertTrue(Files.readString(output).contains("example.acting.preview"))
            if (PipelineSourceAction.VALIDATE in sources.sourceActions) {
                val convertedSource = PipelineSourceSelection(output.toUri(), converted.identity)
                assertTrue(value(sources.validateSource(convertedSource)).none { it.severity == "error" })
            }
            assertEquals(input.contentDigest, digest(source))

            Files.writeString(source, "\n", APPEND)
            assertEquals("pipeline.source-changed", failure(sources.convertSource(selected, approval)))
            assertEquals(converted.identity, digest(output))
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun checksStandaloneValidationAgainstTheInstalledCommandCatalogue() {
        val project = InstalledSdkProject(root)
        val environment = project.initialize()
        val source = copyActingPipelinePreview(project.root).toRealPath()
        val input = PipelineSourceSelection(source.toUri(), digest(source))
        val supportsValidation =
            project.sdkCommand(listOf("--help")).lineSequence().any {
                it.startsWith("  validate --pipeline ")
            }
        SargaSdkAdapter().use { adapter ->
            val sources = value(adapter.pipelineSources(environment.workspace, environment.sdk))
            val result = sources.validateSource(input)
            if (supportsValidation) {
                assertTrue(value(result).none { it.severity == "error" })
                val invalid = Files.writeString(source.resolveSibling("invalid.yaml"), "schema_version: [\n")
                val selection = PipelineSourceSelection(invalid.toUri(), digest(invalid))
                val rejected = sources.validateSource(selection) as Result.Failure
                val diagnostic = rejected.diagnostics.single()
                assertEquals("sdk.command", diagnostic.code)
                assertTrue(diagnostic.message.contains("Invalid YAML"))
                assertTrue(diagnostic.message.contains("invalid.yaml:2:1"))
                assertEquals(selection.contentDigest, digest(invalid))
            } else {
                assertEquals("sdk.unsupported", failure(result))
            }
        }
        assertEquals(input.contentDigest, digest(source))
        assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
}

internal fun copyActingPipelinePreview(project: Path): Path {
    val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
    val pipelines = Files.createDirectory(project.resolve("pipelines"))
    return Files.copy(
        reference.resolve("examples/blender/acting/pipelines/preview.yaml"),
        pipelines.resolve("preview.yaml"),
    )
}
