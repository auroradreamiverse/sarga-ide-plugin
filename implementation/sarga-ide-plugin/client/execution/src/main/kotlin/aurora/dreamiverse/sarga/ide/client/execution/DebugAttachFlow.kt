package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugAttachApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebuggerPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession

class DebugAttachFlow(
    private val launch: GameLaunchFlow,
    private val debugger: DebuggerPort,
) {
    /** Builds and starts the reviewed managed run, then attaches to its reported role. */
    fun start(
        request: BuildRunRequest,
        role: String,
        approval: DebugAttachApproval?,
    ): Operation<DebugSnapshot> =
        ExecutionOperation("debug-game") {
            val selected = request.launch
            if (role.isBlank() || (selected.roles.isNotEmpty() && role !in selected.roles)) {
                reject("execution.debug-role", "Choose a debugger role from the launch selection.")
            }
            if (approval == null) {
                reject("execution.debug-review-required", "Start Build and Attach from an editor that reviews the live SDK plan.")
            }
            accept(debugger.checkManagedAttach(selected.target, selected.destinationId))
            val managed = selected.copy(debug = false, roles = selected.roles.ifEmpty { listOf(role) })
            val running = startChild { launch.buildAndRun(request.copy(launch = managed)) }
            var attached = false
            try {
                val session = await(running) { managedRole(it, role) != null }
                val ref =
                    managedRole(session, role)
                        ?: reject("execution.debug-role", "The launch exited before the selected role could attach.")
                val attach = DebugRequest(ref, ref.nativeBinding?.worldId, ref.build.identity)
                attached = finishWith(startChild { debugger.attach(attach, approval) })
            } finally {
                if (!attached) running.cancel()
                keepRunTracked(running)
            }
        }

    private fun managedRole(
        session: RunSession,
        role: String,
    ): RunRef? {
        val reported = session.roles.singleOrNull { it.role == role && it.sdkReview != null }
        val attachable = session.readiness == "ready" || session.readiness == "unavailable"
        return reported?.takeIf { session.phase == OperationPhase.RUNNING && attachable }
    }

    private fun keepRunTracked(operation: Operation<RunSession>) {
        Thread.startVirtualThread {
            operation.events().use { events -> events.forEach { _ -> } }
        }
    }

    fun attach(request: DebugRequest, approval: DebugAttachApproval?) = debugger.attach(request, approval)
    fun observe(session: DebugSessionRef) = debugger.observe(session)
    fun command(command: DebugCommand) = debugger.command(command)
    fun detach(run: RunRef) = debugger.detach(run)
}
