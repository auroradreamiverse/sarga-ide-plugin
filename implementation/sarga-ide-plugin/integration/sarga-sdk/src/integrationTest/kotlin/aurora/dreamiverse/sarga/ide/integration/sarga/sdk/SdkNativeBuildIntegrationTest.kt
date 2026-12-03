package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(NATIVE_BUILD_TIMEOUT_SECONDS)
class SdkNativeBuildIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun publishesAndOpensTheDeclaredLotusCompilationReceipt() {
        val request = request("compile")
        SargaSdkAdapter().use { adapter ->
            assertTrue(value(adapter.check(request)).isEmpty())
            val build = adapter.build(request)
            val events = build.events().use { it.toList() }
            assertEquals(events.indices.map(Int::toLong), events.map { it.sequence })
            assertEquals(1, events.count { it.terminal != null })
            val terminal = events.last()
            val output = value(checkNotNull(terminal.terminal))
            val archive = checkNotNull(output.primary)
            assertEquals(OperationPhase.COMPLETED, terminal.phase)
            assertEquals(listOf(archive), terminal.outputs)
            assertEquals("jvm-class-archive", archive.format)
            assertEquals(build.id, archive.producer)
            assertEquals("${archive.nativeOperationId}.compile", archive.receiptId)
            assertTrue(events.dropLast(1).any { it.outputs == listOf(archive) })
            assertEquals(archive.identity, digest(Path.of(archive.uri)))
            val viewed = value(value(adapter.bind(request.target)).artefacts.open(archive))
            assertEquals(archive.receiptId, viewed.metadata["receiptId"])
            assertTrue(viewed.representation.orEmpty().contains(".class"))
        }
    }

    @Test
    fun cancelsTheLotusPackageStageAndKeepsTheCompletedCompilationReceipt() {
        val request = request("plan-archive")
        SargaSdkAdapter().use { adapter ->
            val build = adapter.build(request)
            build.events().use { stream ->
                stream.filter { it.stage == "package" && it.phase == OperationPhase.RUNNING }.findFirst().orElseThrow()
            }
            value(build.cancel())
            val terminal = build.events().use { it.toList().last() }
            val cancelled = checkNotNull(terminal.terminal) as Result.Failure
            assertEquals(OperationPhase.CANCELLED, terminal.phase)
            assertTrue(cancelled.diagnostics.any { it.code == "BUILD_STAGE" })
            val archive = terminal.outputs.single()
            assertEquals("jvm-class-archive", archive.format)
            val artefacts = value(adapter.bind(request.target)).artefacts
            val visible = value(artefacts.browse(ArtefactQuery(request.target, archive.format, build.id, null)))
            assertEquals(listOf(archive), visible.items.map { it.ref })
        }
    }

    @Test
    fun rejectsAnUnavailableNativeBuildSelectionBeforeExecuting() {
        val request = request("compile").copy(role = "unavailable-role")
        SargaSdkAdapter().use { adapter ->
            val validation = adapter.check(request) as Result.Failure
            val terminal = adapter.build(request).events().use { it.toList().last() }
            assertEquals("sdk.build-selection", validation.diagnostics.single().code)
            assertEquals(OperationPhase.FAILED, terminal.phase)
            assertEquals(validation, terminal.terminal)
            assertTrue(terminal.outputs.isEmpty())
        }
    }

    private fun request(action: String): BuildRequest {
        val project = copyLotusProject(root, "lotus-native-$action")
        val workspace = WorkspaceRef("lotus-native", project.toUri(), 1)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val graph = digest(project.resolve("sarga.project.json"))
        val target = TargetRef(workspace, ":", "component-band", sdk, graph, SourceDialect.KOTLIN)
        val grant = ActionGrant(workspace, action, true, graph, "approved")
        return BuildRequest(target, "jvm", "main", "macos", "aarch64", "local-jvm", action, grant)
    }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val NATIVE_BUILD_TIMEOUT_SECONDS = 180L
