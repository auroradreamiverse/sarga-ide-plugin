package aurora.dreamiverse.sarga.ide.service.execution.run

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class RunSessionsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `retains the original build and exact role even when events replay or the target changes`() {
        val sessions = RunSessions()
        val plan = plan()
        val role = RunRef("run-1", checkNotNull(plan.resolvedBuild), "local", "preview", "123")
        val process = RunSession(role.id, plan, listOf(role), OperationPhase.RUNNING, emptyList())
        val started = event(process, 2)
        assertEquals(Result.Success(Unit), sessions.update(started, plan))
        assertEquals(Result.Success(process), sessions.read(role))
        assertInstanceOf(Result.Failure::class.java, sessions.read(role.copy(processId = "456")))

        val foreign = process.copy(roles = listOf(role.copy(destinationId = "device")))
        assertInstanceOf(Result.Failure::class.java, sessions.update(event(foreign, 3), plan))
        assertEquals(Result.Success(process), sessions.read(role))

        val finished = process.copy(phase = OperationPhase.COMPLETED)
        assertEquals(Result.Success(Unit), sessions.update(event(finished, 4), plan))
        assertEquals(Result.Success(Unit), sessions.update(started, plan))
        assertEquals(Result.Success(finished), sessions.read(role))
    }

    @Test
    fun `accepts an SDK installation snapshot before a process can be controlled`() {
        val sessions = RunSessions()
        val plan = plan()
        val role = RunRef("run-1", checkNotNull(plan.resolvedBuild), "local", "preview", "123")
        val installed =
            RunSession(
                role.id,
                plan,
                emptyList(),
                OperationPhase.RUNNING,
                emptyList(),
                readiness = "pending",
                installReceiptId = "installed-preview",
                nativeState = "installed",
            )
        assertEquals(Result.Success(Unit), sessions.update(event(installed, 1), plan))
        assertInstanceOf(Result.Failure::class.java, sessions.read(role))

        val ready = installed.copy(roles = listOf(role), readiness = "ready", nativeState = "ready")
        assertEquals(Result.Success(Unit), sessions.update(event(ready, 2), plan))
        assertEquals(Result.Success(ready), sessions.read(role))
    }

    private fun event(session: RunSession, sequence: Long): OperationEvent<RunSession> =
        OperationEvent(session.id, sequence, "process", session.phase, null, emptyList(), emptyList(), null, session)

    private fun plan(): LaunchPlan {
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val target = TargetRef(workspace, ":art", "main", "sarga", "graph", SourceDialect.KOTLIN)
        val build = ArtefactRef(root.resolve("review.splan").toUri(), "splan", "content", target, "build", null)
        val grant = ActionGrant(workspace, "run", true, target.graphFingerprint, "approved")
        val request = LaunchRequest(target, build, "local", "main", null, null, emptyList(), listOf("preview"), false, grant)
        val destination = RunDestination("local", "macOS", "local", "1", "aarch64", CapabilitySet(setOf("run"), emptyMap(), "1"))
        return LaunchPlan(request, destination, build, emptyList())
    }
}
