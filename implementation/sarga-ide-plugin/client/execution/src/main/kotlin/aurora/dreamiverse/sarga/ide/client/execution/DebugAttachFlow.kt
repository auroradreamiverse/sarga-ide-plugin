package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebuggerPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession

@Suppress("TooManyFunctions") // Coordinates debugger controls and session reads.
class DebugAttachFlow(
    private val launch: GameLaunchFlow,
    private val debugger: DebuggerPort,
) : DebugSessionAccess {
    /** Uses the authorized launch or managed attach path for the exact build and role. */
    fun start(
        request: BuildRunRequest,
        role: String,
    ): Operation<DebugSnapshot> =
        if (request.debugGrant?.action == "debug.launch" && role in request.launch.roles) {
            launch.buildAndDebug(request) { reviewed ->
                debugger.launch(DebugLaunchRequest(reviewed, checkNotNull(request.debugGrant)))
            }
        } else {
            startForAttach(request, role)
        }

    /** Starts a configuration stop on the exact retained build without rebuilding it. */
    fun startExisting(request: DebugLaunchRequest) = launch.debugExisting(request, debugger::launch)

    private fun startForAttach(
        request: BuildRunRequest,
        role: String,
    ): Operation<DebugSnapshot> =
        ExecutionOperation("debug-game") {
            val selected = request.launch
            val grant = approveLaunch(request, role)
            val managed = selected.copy(debug = false, roles = selected.roles.ifEmpty { listOf(role) })
            val running = startChild { launch.buildAndRun(request.copy(launch = managed)) }
            var attached = false
            try {
                val session = await(running) { managedRole(it, role) != null }
                val ref =
                    managedRole(session, role)
                        ?: reject("execution.debug-role", "The launch exited before the selected role could attach.")
                val attach = DebugRequest(ref, ref.nativeBinding?.worldId, ref.build.identity, grant)
                attached = finishWith(startChild { debugger.attach(attach) })
            } finally {
                if (!attached) running.cancel()
                keepRunTracked(running)
            }
        }

    /** Starts a reviewed run under the editor host so its adapter can attach independently. */
    fun runForAttach(request: BuildRunRequest): Operation<RunSession> =
        ExecutionOperation("debug-game-run") {
            val selected = request.launch
            val role =
                selected.roles.singleOrNull()
                    ?: reject("execution.debug-role", "Choose one role to debug in the reviewed launch.")
            approveLaunch(request, role)
            finishWith(startChild { launch.buildAndRun(request.copy(launch = selected.copy(debug = false))) })
        }

    private fun <T> ExecutionOperation<T>.approveLaunch(
        request: BuildRunRequest,
        role: String,
    ): ActionGrant {
        val selected = request.launch
        if (role.isBlank() || (selected.roles.isNotEmpty() && role !in selected.roles)) {
            reject("execution.debug-role", "Choose a debugger role from the launch selection.")
        }
        val grant = approve(request.debugGrant, selected.target, "debug.attach")
        accept(debugger.checkManagedAttach(selected.target, selected.destinationId))
        return grant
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

    override fun adopt(request: DebugSessionAdoption) = debugger.adopt(request)

    fun attach(request: DebugRequest) = debugger.attach(request)

    fun observe(session: DebugSessionRef) = debugger.observe(session)

    fun command(command: DebugCommand) = debugger.command(command)

    /** Reads the current debugger binding without changing the attachment. */
    fun currentSession(run: RunRef) = debugger.currentSession(run)

    fun detach(run: RunRef) = debugger.detach(run)
}
