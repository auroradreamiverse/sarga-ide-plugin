package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class RuntimeInspectionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `reports missing live operations from the installed SDK and checks inspection authorization`() {
        val workspace = WorkspaceRef("arena", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "client", System.getenv("SARGA_SDK_EXECUTABLE"), "graph", SourceDialect.KOTLIN)
        val build = ArtefactRef(root.resolve("client.jar").toUri(), "jar", "compiled", target, "build-1", null)
        val run = RunRef("review-run", build, "local", "client", ProcessHandle.current().pid().toString())
        val query = InspectionQuery(run, "Arena", "Camera", setOf("lighting"), 9L)
        val grant = ActionGrant(workspace, "inspection.capture", true, target.graphFingerprint, "approved")
        val request = CaptureRequest(query, "screenshot", null, grant)
        SargaSdkAdapter().use { sdk ->
            val service = RuntimeInspectionService(sdk)
            val observation = assertInstanceOf(Result.Failure::class.java, service.inspect(query))
            assertEquals("sdk.unsupported", observation.diagnostics.single().code)
            assertTrue(observation.diagnostics.single().message.contains("live runtime inspection"))
            assertEquals("inspection.selection", failure(service.inspect(query.copy(observedAt = -1))))
            assertEquals("inspection.capture-selection", failure(terminal(service.capture(request.copy(duration = Duration.ZERO)))))
            assertEquals("inspection.unapproved", failure(terminal(service.capture(request.copy(grant = grant.copy(trusted = false))))))
            assertEquals("sdk.unsupported", failure(terminal(service.capture(request))))
            assertEquals("inspection.unapproved", failure(service.openNative(run, "frame-debugger", grant)))
            val handoff = grant.copy(action = "inspection.open-native")
            assertEquals("sdk.unsupported", failure(service.openNative(run, "frame-debugger", handoff)))
        }
    }

    private fun <T> terminal(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
