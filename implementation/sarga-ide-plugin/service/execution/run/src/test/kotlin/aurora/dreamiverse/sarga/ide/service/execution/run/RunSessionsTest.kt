package aurora.dreamiverse.sarga.ide.service.execution.run

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InstallReceipt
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
        val base = plan()
        val build = checkNotNull(base.resolvedBuild).copy(receiptId = "beacon-tablet-package")
        val plan = base.copy(request = base.request.copy(entry = "BeaconLaunch", build = build), resolvedBuild = build)
        val role = RunRef("run-1", checkNotNull(plan.resolvedBuild), "local", "preview", "123")
        val receipt =
            InstallReceipt(
                "installed-preview",
                "beacon-tablet-package",
                build.identity,
                "BeaconLaunch",
                "preview",
                "local",
                "com.aurora.beaconrun",
                "emulator-5554",
            )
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
                installation = receipt,
            )
        assertEquals(Result.Success(Unit), sessions.update(event(installed, 1), plan))
        assertInstanceOf(Result.Failure::class.java, sessions.read(role))

        val unrelated =
            listOf(
                receipt.copy(nativeDeviceId = "emulator-5556"),
                receipt.copy(buildReceiptId = "previous-beacon-package"),
                receipt.copy(inputDigest = "replaced-build"),
                receipt.copy(entryId = "BeaconBenchmark"),
                receipt.copy(roleId = "dedicatedServer"),
                receipt.copy(receiptId = "previous-install"),
                receipt.copy(destinationId = "another-destination"),
            )
        for (replacement in unrelated) {
            val rejected = sessions.update(event(installed.copy(installation = replacement), 2), plan)
            val failure = assertInstanceOf(Result.Failure::class.java, rejected)
            assertEquals("run.session-mismatch", failure.diagnostics.single().code)
        }

        val beforeBuild = plan.copy(request = plan.request.copy(build = null), resolvedBuild = null)
        val premature = sessions.update(event(installed.copy(launch = beforeBuild), 2), beforeBuild)
        assertInstanceOf(Result.Failure::class.java, premature)
        assertEquals(Result.Success(Unit), sessions.update(event(installed, 2).copy(snapshot = null), plan))

        val ready = installed.copy(roles = listOf(role), readiness = "ready", nativeState = "ready")
        assertEquals(Result.Success(Unit), sessions.update(event(ready, 2), plan))
        assertEquals(Result.Success(ready), sessions.read(role))

        val defaults = plan.copy(request = plan.request.copy(entry = null, roles = emptyList()))
        val initialized = installed.copy(launch = defaults)
        assertEquals(Result.Success(Unit), RunSessions().update(event(initialized, 1), defaults))
    }

    @Test
    fun rejectsReportsForADifferentSessionLaunchPhaseOrOutputOwner() {
        val sessions = RunSessions()
        val plan = plan()
        val build = checkNotNull(plan.resolvedBuild)
        val role = RunRef("run-1", build, "local", "preview", "123")
        val log = build.copy(format = "stdout", producer = role.id)
        val process = RunSession(role.id, plan, listOf(role), OperationPhase.RUNNING, listOf(log))
        val current = event(process, 2)
        assertEquals(Result.Success(Unit), sessions.update(current, plan))
        val changedRole = role.copy(role = "server")
        val foreignTarget = plan.request.target.copy(target = "preview")
        val invalid =
            listOf(
                process.copy(id = "foreign"),
                process.copy(launch = plan.copy(request = plan.request.copy(entry = ":alternate"))),
                process.copy(phase = OperationPhase.COMPLETED),
                process.copy(outputs = listOf(log.copy(target = foreignTarget))),
                process.copy(logs = listOf(log.copy(producer = "previous-run"))),
                process.copy(roles = emptyList()),
                process.copy(roles = listOf(role, role.copy(processId = "456"))),
                process.copy(roles = listOf(changedRole)),
                process.copy(roles = listOf(role.copy(id = "foreign"))),
                process.copy(roles = listOf(role.copy(build = build.copy(identity = "changed")))),
                process.copy(roles = listOf(role.copy(role = ""))),
                process.copy(roles = listOf(role.copy(processId = ""))),
            )
        for (snapshot in invalid) {
            val result = sessions.update(current.copy(sequence = 3, snapshot = snapshot), plan)
            val failure = assertInstanceOf(Result.Failure::class.java, result)
            assertEquals("run.session-mismatch", failure.diagnostics.single().code)
            assertEquals(Result.Success(process), sessions.read(role))
        }
    }

    @Test
    fun retainsCompletedOutputsAndOnlyTheExactPreviouslyStartedRole() {
        val sessions = RunSessions()
        val selected = plan()
        val plan = selected.copy(request = selected.request.copy(roles = emptyList()))
        val build = checkNotNull(plan.resolvedBuild)
        val role = RunRef("run-2", build, "local", "main", "123")
        val log = build.copy(format = "stdout", producer = role.id)
        val process = RunSession(role.id, plan, listOf(role), OperationPhase.RUNNING, listOf(log))
        assertEquals(Result.Success(Unit), sessions.update(event(process, 2), plan))
        val success = process.copy(phase = OperationPhase.COMPLETED, outputs = listOf(build.copy(producer = role.id)))
        val completion = event(success, 3).copy(snapshot = null, terminal = Result.success(success))
        assertEquals(Result.Success(Unit), sessions.update(completion, plan))
        assertEquals(Result.Success(success), sessions.read(role))
        assertInstanceOf(Result.Failure::class.java, sessions.read(role.copy(id = "never-started")))
    }

    private fun event(
        session: RunSession,
        sequence: Long,
    ): OperationEvent<RunSession> =
        OperationEvent(session.id, sequence, "process", session.phase, null, emptyList(), emptyList(), null, session)

    private fun plan(): LaunchPlan {
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val target = TargetRef(workspace, ":art", "main", "sarga", "graph", SourceDialect.KOTLIN)
        val build = ArtefactRef(root.resolve("review.splan").toUri(), "splan", "content", target, "build", null)
        val grant = ActionGrant(workspace, "run", true, target.graphFingerprint, "approved")
        val request =
            LaunchRequest(target, build, "local", "main", null, null, emptyList(), listOf("preview"), false, grant)
        val destination =
            RunDestination("local", "macOS", "local", "1", "aarch64", CapabilitySet(setOf("run"), emptyMap(), "1"))
        return LaunchPlan(request, destination, build, emptyList())
    }
}
