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
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
    fun exposesTheSdkConversionDiagnosticWithoutPublishingInvalidAuthoredSource() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val invalid = Files.writeString(project.root.resolve("invalid.yaml"), "schema_version: [\n").toRealPath()
        val output = invalid.resolveSibling("InvalidConverted.sarga")
        val source = PipelineSourceSelection(invalid.toUri(), digest(invalid))
        val selection =
            PipelineConversionSelection(target.workspace, source, PipelineSourceFormat.SARGA, output.toUri())
        val approved =
            ActionGrant(
                target.workspace,
                PipelineConversionSelection.ACTION,
                true,
                selection.approvalFingerprint,
                "Review invalid input",
            )
        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.pipelineSources(target.workspace, target.sdk))
            val diagnostic = (pipelines.convertSource(selection, approved) as Result.Failure).diagnostics.single()
            assertEquals("sdk.command", diagnostic.code)
            assertTrue(diagnostic.message.contains("Invalid YAML"), diagnostic.message)
            assertTrue(diagnostic.message.contains("invalid.yaml"), diagnostic.message)
            assertEquals(source.contentDigest, digest(invalid))
            assertFalse(Files.exists(output))
        }
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX, OS.MAC)
    @ValueSource(strings = ["outside", "missing", "directory", "alias", "stale bytes", "different workspace"])
    fun refusesToConvertOrValidateAFileThatIsNoLongerTheReviewedSource(scenario: String) {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val original = copyActingPipelinePreview(project.root).toRealPath()
        val pin = digest(original)
        val file =
            when (scenario) {
                "outside" -> Files.copy(original, root.resolve("outside.yaml"))
                "missing" -> original.resolveSibling("missing.yaml")
                "directory" -> original.parent
                "alias" -> Files.createSymbolicLink(original.resolveSibling("alias.yaml"), original.fileName)
                else -> original
            }
        val workspace =
            if (scenario == "different workspace") {
                target.workspace.copy(revision = target.workspace.revision + 1)
            } else {
                target.workspace
            }
        val source = PipelineSourceSelection(file.toUri(), pin)
        if (scenario == "stale bytes") Files.writeString(original, "\n# Document changed after review\n", APPEND)
        val output = project.root.resolve("ActingPreview.sarga")
        val selection = PipelineConversionSelection(workspace, source, PipelineSourceFormat.SARGA, output.toUri())
        val approved =
            ActionGrant(
                workspace,
                PipelineConversionSelection.ACTION,
                true,
                selection.approvalFingerprint,
                "Review acting preview",
            )
        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.pipelineSources(target.workspace, target.sdk))
            if (scenario == "different workspace") {
                assertEquals("pipeline.unapproved", failure(pipelines.convertSource(selection, approved)))
                assertTrue(value(pipelines.validateSource(source)).isEmpty())
            } else {
                assertEquals("pipeline.source-changed", failure(pipelines.convertSource(selection, approved)))
                assertEquals("pipeline.source-changed", failure(pipelines.validateSource(source)))
            }
            assertFalse(Files.exists(output))
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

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
