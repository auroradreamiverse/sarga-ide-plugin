package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebuggerPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef

class DebugAttachFlow(
    private val launch: GameLaunchFlow,
    private val debugger: DebuggerPort,
) {
    fun start(request: BuildRunRequest, role: String): Operation<DebugSnapshot> = ExecutionOperation("debug-game") {
        val selected = request.launch
        if (role.isBlank() || (selected.roles.isNotEmpty() && role !in selected.roles)) {
            reject("execution.debug-role", "Choose a debugger role from the launch selection.")
        }
        val grant = approve(request.debugGrant, selected.target, "debug.attach")
        val debugLaunch = selected.copy(debug = true, roles = selected.roles.ifEmpty { listOf(role) })
        val running = startChild { launch.buildAndRun(request.copy(launch = debugLaunch)) }
        var attached = false
        try {
            val session = await(running) { snapshot ->
                snapshot.phase == OperationPhase.RUNNING && snapshot.roles.any { it.role == role }
            }
            val ref = session.roles.singleOrNull { it.role == role }
                ?.takeIf { session.phase == OperationPhase.RUNNING }
                ?: reject("execution.debug-role", "The launch exited before the selected role could attach.")
            val attach = DebugRequest(ref, null, ref.build.identity, grant)
            attached = finishWith(startChild { debugger.attach(attach) })
        } finally {
            if (!attached) running.cancel()
        }
    }

    fun attach(request: DebugRequest) = debugger.attach(request)
    fun observe(session: DebugSessionRef) = debugger.observe(session)
    fun command(command: DebugCommand) = debugger.command(command)
    fun detach(run: RunRef) = debugger.detach(run)
}
