package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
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

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class DebuggerServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `returns the installed SDK capability failure and releases the pending attachment`() {
        val workspace = WorkspaceRef("arena", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "client", System.getenv("SARGA_SDK_EXECUTABLE"), "graph", SourceDialect.KOTLIN)
        val build = ArtefactRef(root.resolve("arena.jar").toUri(), "jar", "verified-build", target, "build-1", null)
        val run = RunRef("run-1", build, "local", "client", ProcessHandle.current().pid().toString())
        val grant = ActionGrant(workspace, "debug.attach", true, target.graphFingerprint, "approved")
        val request = DebugRequest(run, "arena", build.identity, grant)
        SargaSdkAdapter().use { sdk ->
            val debugger = DebuggerService(sdk)
            val mismatched = debugger.attach(request.copy(expectedBuild = "different"))
            assertEquals("debug.unapproved", failure(mismatched.events().use { checkNotNull(it.toList().last().terminal) }).code)
            repeat(2) {
                val attach = debugger.attach(request)
                val events = attach.events().use { it.toList() }
                assertTrue(events.all { it.operationId == attach.id && it.snapshot == null })
                val problem = failure(checkNotNull(events.last().terminal))
                assertEquals("sdk.unsupported", problem.code)
                assertTrue(problem.message.contains("runtime debugging"))
            }
            val step = DebugCommand(run, "step-over", null, null, null, null, "unattached")
            assertEquals("debug.not-attached", failure(debugger.command(step)).code)
            assertEquals("debug.not-attached", failure(debugger.detach(run)).code)
        }
    }

    private fun failure(result: Result<*>) =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single()
}
