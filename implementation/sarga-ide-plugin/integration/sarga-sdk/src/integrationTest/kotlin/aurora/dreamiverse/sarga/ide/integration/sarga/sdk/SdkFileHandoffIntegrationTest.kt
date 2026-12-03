package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkFileHandoffIntegrationTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    @Timeout(SDK_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun discardsTheConversionWhenItsSourceMovesOrItsOutputFormatIsUnsupported(moveBeforeConversion: Boolean) {
        val project = InstalledSdkProject(root)
        val installed = project.initialize()
        val target = installed.copy(sdk = writeSdkLauncher(root, "/sdk-file-handoff.sh").toString())
        val source = registerPreview(project.root)
        val authored = Files.readString(source)

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val inspection = inspectPreview(pipelines, target)

            val moveBefore = project.root.resolve("move-before-conversion")
            if (moveBeforeConversion) Files.createFile(moveBefore)
            val changed = pipelines.graph(inspection) as Result.Failure
            assertEquals("pipeline.source-changed", changed.diagnostics.single().code)
            assertFalse(Files.exists(source))
            val moved = project.root.resolve("moved-preview.yaml")
            assertEquals(authored, Files.readString(moved))
            val scratch = Path.of(Files.readString(project.root.resolve("conversion-output-path")).trim()).parent
            assertFalse(Files.exists(scratch))

            Files.deleteIfExists(moveBefore)
            Files.move(moved, source)
            val unsupported = Files.writeString(project.root.resolve("conversion-fault"), "unsupported-schema")
            val incompatible = pipelines.graph(inspection) as Result.Failure
            assertEquals("pipeline.graph", incompatible.diagnostics.single().code)
            assertEquals(
                "The CLI returned an unsupported pipeline document.",
                incompatible.diagnostics.single().message,
            )
            val converted = Path.of(Files.readString(project.root.resolve("conversion-output-path")).trim())
            assertFalse(Files.exists(converted.parent))
            Files.delete(unsupported)

            val restored = value(pipelines.graph(inspection))
            assertEquals(listOf("performance", "preview"), restored.nodes.map { it.id })
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "fractional-schema",
            "oversized-schema",
            "fractional-identity",
            "oversized-identity",
            "duplicate-node",
        ],
    )
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun rejectsInvalidNativeGraphIdentity(mode: String) {
        val project = InstalledSdkProject(root)
        val target = project.initialize().copy(sdk = writeSdkLauncher(root, "/sdk-file-handoff.sh").toString())
        val source = registerPreview(project.root)
        val original = Files.readString(source)
        Files.writeString(project.root.resolve("conversion-fault"), mode)

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val inspection = inspectPreview(pipelines, target)
            val diagnostic = (pipelines.graph(inspection) as Result.Failure).diagnostics.single()
            val expected =
                if (mode == "duplicate-node") {
                    "The pipeline declaration contains duplicate node IDs."
                } else {
                    "The CLI returned an unsupported pipeline document."
                }
            assertEquals("pipeline.graph", diagnostic.code)
            assertEquals(expected, diagnostic.message)
            assertEquals(original, Files.readString(source))
            val output = Path.of(Files.readString(project.root.resolve("conversion-output-path")).trim())
            assertFalse(Files.exists(output.parent))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun keepsValidBindingsVisibleWhenNativeTypesHaveInvalidVersions() {
        val project = InstalledSdkProject(root)
        val target = project.initialize().copy(sdk = writeSdkLauncher(root, "/sdk-file-handoff.sh").toString())
        registerPreview(project.root)
        Files.writeString(project.root.resolve("conversion-fault"), "invalid-type-versions")

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val graph = value(pipelines.graph(inspectPreview(pipelines, target)))
            val performance = graph.nodes.single { it.id == "performance" }
            val preview = graph.nodes.single { it.id == "preview" }
            assertEquals("performance", performance.label)
            assertFalse("native-dependencies" in performance.inputTypes)
            assertFalse("blender" in preview.inputTypes)
            assertEquals("sarga.acting.blender-preview@1", preview.inputTypes["subject"])
            assertEquals("sarga.audio.native-clip-bundle@1", performance.inputTypes["audio"])
            assertEquals("performance", graph.handoffs.single().fromNode)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun keepsValidGraphDetailsWhenOptionalBindingsAreIncomplete() {
        val project = InstalledSdkProject(root)
        val target = project.initialize().copy(sdk = writeSdkLauncher(root, "/sdk-file-handoff.sh").toString())
        val source = registerPreview(project.root)
        val original = Files.readString(source)
        Files.writeString(project.root.resolve("conversion-fault"), "untyped-graph-bindings")

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val graph = value(pipelines.graph(inspectPreview(pipelines, target)))
            val preview = graph.nodes.single { it.id == "preview" }
            assertEquals("preview", preview.label)
            assertTrue(preview.parameterTypes.isEmpty())
            assertEquals("sarga.acting.blender-preview@1", preview.inputTypes["subject"])
            assertEquals("performance", graph.handoffs.single().fromNode)
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun reportsWhenTheNativeCompilerArchiveMovesBeforeTheBuildReceiptIsRecorded() {
        val project = copyLotusProject(root, "lotus-band")
        val workspace = WorkspaceRef("lotus-band", project.toUri(), 1L)
        val sdk = writeSdkLauncher(root, "/sdk-file-handoff.sh").toString()
        val target = TargetRef(workspace, ":", "band", sdk, "lotus-band-graph", SourceDialect.KOTLIN)
        val request = BuildRequest(target, "band", "component", "jvm", "any", null, "compile", grant(target, "compile"))

        SargaSdkAdapter().use { adapter ->
            val operation = adapter.build(request)
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            assertEquals(OperationPhase.FAILED, terminal.phase)
            val diagnostic = (terminal.terminal as Result.Failure).diagnostics.single()
            assertEquals("sdk.build-output", diagnostic.code)
            assertTrue(diagnostic.message.contains("code.jar"))
            assertTrue(events.all { it.outputs.isEmpty() })
            val artefacts = value(adapter.bind(target)).artefacts
            assertTrue(value(artefacts.browse(ArtefactQuery(target, "jar", operation.id, null))).items.isEmpty())
            ZipFile(project.resolve("moved-code.jar").toFile()).use { archive ->
                assertTrue(archive.entries().asSequence().any { it.name.endsWith(".splan") })
            }
        }
    }

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun doesNotRecordANativeArchiveThatWasMovedOutsideTheWorkspace() {
        val project = copyLotusProject(root, "lotus-band-with-relocated-output")
        val workspace = WorkspaceRef("lotus-band", project.toUri(), 1L)
        val launcher = writeSdkLauncher(root, "/sdk-file-handoff.sh")
        val target = TargetRef(workspace, ":", "band", launcher.toString(), "lotus-band-graph", SourceDialect.KOTLIN)
        val request = BuildRequest(target, "band", "component", "jvm", "any", null, "compile", grant(target, "compile"))
        val external = root.resolve("published-band.jar")
        Files.writeString(project.resolve("relocate-compile-output"), external.toString())

        SargaSdkAdapter().use { adapter ->
            val operation = adapter.build(request)
            val events = operation.events().use { it.toList() }
            val terminal = events.last()
            assertEquals(OperationPhase.FAILED, terminal.phase)
            val diagnostic = (terminal.terminal as Result.Failure).diagnostics.single()
            assertEquals("sdk.build-output", diagnostic.code)
            assertTrue(diagnostic.message.contains("published archive is outside the workspace"), diagnostic.message)
            assertTrue(events.all { it.outputs.isEmpty() })
            val artefacts = value(adapter.bind(target)).artefacts
            assertTrue(value(artefacts.browse(ArtefactQuery(target, "jar", operation.id, null))).items.isEmpty())
            ZipFile(external.toFile()).use { archive ->
                assertTrue(archive.entries().asSequence().any { it.name.endsWith(".splan") })
            }
        }
    }

    private fun registerPreview(project: Path): Path {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val authored = reference.resolve("examples/blender/acting/pipelines/preview.yaml")
        val source = Files.copy(authored, project.resolve("preview.yaml"))
        Files.writeString(
            project.resolve("sarga.run.json"),
            """{"pipelines":[{"id":":acting-preview","source":"preview.yaml"}]}""",
        )
        return source
    }

    private fun inspectPreview(
        pipelines: SdkPipelineAccess,
        target: TargetRef,
    ): PipelineRequest {
        val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
        val entry = value(pipelines.discover(query)).items.single()
        val approval = grant(target, "pipeline.inspect")
        return PipelineRequest(target, checkNotNull(entry.ref), null, emptyList(), null, approval, entry)
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val SDK_TIMEOUT_SECONDS = 120L
    }
}
