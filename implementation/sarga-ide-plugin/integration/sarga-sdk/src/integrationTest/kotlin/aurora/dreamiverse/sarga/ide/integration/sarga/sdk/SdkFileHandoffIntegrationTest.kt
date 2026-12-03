package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkFileHandoffIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun discardsTheNativeConversionWhenTheSelectedSourceMovesDuringInspection() {
        val project = InstalledSdkProject(root)
        val installed = project.initialize()
        val target = installed.copy(sdk = sdkLauncher().toString())
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val authored = reference.resolve("examples/blender/acting/pipelines/preview.yaml")
        val source = Files.copy(authored, project.root.resolve("preview.yaml"))
        Files.writeString(
            project.root.resolve("sarga.run.json"),
            """{"pipelines":[{"id":":acting-preview","source":"preview.yaml"}]}""",
        )

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
            val entry = value(pipelines.discover(query)).items.single()
            val inspection =
                PipelineRequest(
                    target,
                    checkNotNull(entry.ref),
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.inspect"),
                    entry,
                )

            val changed = pipelines.graph(inspection) as Result.Failure
            assertEquals("pipeline.source-changed", changed.diagnostics.single().code)
            assertFalse(Files.exists(source))
            val moved = project.root.resolve("moved-preview.yaml")
            assertEquals(Files.readString(authored), Files.readString(moved))
            val scratch = Path.of(Files.readString(project.root.resolve("conversion-output-path")).trim()).parent
            assertFalse(Files.exists(scratch))

            Files.move(moved, source)
            val restored = value(pipelines.graph(inspection))
            assertEquals(listOf("performance", "preview"), restored.nodes.map { it.id })
        }
    }

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun reportsWhenTheNativeCompilerArchiveMovesBeforeTheBuildReceiptIsRecorded() {
        val project = copyLotusProject(root, "lotus-band")
        val workspace = WorkspaceRef("lotus-band", project.toUri(), 1L)
        val target =
            TargetRef(workspace, ":", "band", sdkLauncher().toString(), "lotus-band-graph", SourceDialect.KOTLIN)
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

    private fun sdkLauncher(): Path {
        val directory = Files.createDirectory(root.resolve("sdk-launcher"))
        val installed = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        Files.writeString(directory.resolve("installed-sdk"), Path.of(installed).toRealPath().toString())
        val launcher = directory.resolve("sarga")
        val script = checkNotNull(javaClass.getResourceAsStream("/sdk-file-handoff.sh"))
        script.use { Files.copy(it, launcher) }
        check(launcher.toFile().setExecutable(true))
        return launcher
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
