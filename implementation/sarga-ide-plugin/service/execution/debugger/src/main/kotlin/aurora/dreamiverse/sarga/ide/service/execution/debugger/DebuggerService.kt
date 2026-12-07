package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebuggerPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

class DebuggerService(private val sdk: SdkDebugAccess) : DebuggerPort {
    private val state = DebugSessions()
    private val source = DebugSourceMapper()

    override fun checkManagedAttach(
        target: TargetRef,
        destinationId: String,
    ): Result<Unit> = sdk.checkManagedAttach(target, destinationId)

    override fun launch(request: DebugLaunchRequest): Operation<DebugSnapshot> {
        val launch = request.launch
        val target = launch.target
        val grants = listOf(launch.grant to "run", request.grant to "debug.launch")
        val approved =
            grants.all { (grant, action) ->
                grant.trusted && grant.workspace == target.workspace && grant.action == action &&
                    grant.confirmation.isNotBlank() && grant.selectionFingerprint == target.graphFingerprint
            }
        val selected = launch.build?.target == target && launch.destinationId.isNotBlank()
        val interactive = launch.debug && launch.roles.size <= 1 && launch.restartOf == null
        if (!approved || !selected || !interactive) {
            return DebugOperation.rejected(
                debugFailure("debug.unapproved", "Approve the exact native debugger launch."),
            )
        }
        return runCatching {
            DebugOperation(sdk.launch(request), null, state, source, request)
        }.getOrElse { failure ->
            DebugOperation.rejected(debugFailure("debug.provider", failure.message ?: failure.javaClass.simpleName))
        }
    }

    override fun adopt(request: DebugSessionAdoption): Operation<DebugSnapshot> {
        val snapshot = request.snapshot
        val run = snapshot.run
        val target = run.build.target
        val grant = request.grant
        val scoped =
            target != null &&
                grant.workspace == target.workspace &&
                grant.selectionFingerprint == target.graphFingerprint
        val approved = grant.trusted && grant.action == "debug.launch" && grant.confirmation.isNotBlank()
        val stopped = snapshot.mode == "paused" && snapshot.stoppedThreadId != null
        if (!(scoped && approved && stopped)) {
            return DebugOperation.rejected(debugFailure("debug.unapproved", "Select the approved configuration stop."))
        }
        val attachment = DebugRequest(run, snapshot.world, run.build.identity, grant)
        return when (val started = state.begin(attachment)) {
            is Result.Failure -> DebugOperation.rejected(started)
            is Result.Success -> DebugOperation(sdk.adopt(request), started.value, state, source)
        }
    }

    override fun attach(request: DebugRequest): Operation<DebugSnapshot> {
        val run = request.run
        val target = run.build.target
        val grant = request.grant
        if (target == null || request.expectedBuild.isBlank() || request.expectedBuild != run.build.identity ||
            run.id.isBlank() || run.destinationId.isBlank() || run.role.isBlank() || run.processId.isBlank() ||
            request.world?.isBlank() == true || !grant.trusted || grant.action != "debug.attach" ||
            grant.workspace != target.workspace || grant.confirmation.isBlank() || grant.selectionFingerprint.isBlank() ||
            grant.selectionFingerprint != target.graphFingerprint) {
            return DebugOperation.rejected(debugFailure("debug.unapproved", "Approve the exact run, build and debugger context."))
        }
        val started = state.begin(request)
        if (started is Result.Failure) return DebugOperation.rejected(started)
        val attachment = (started as Result.Success).value
        return try {
            DebugOperation(sdk.attach(request), attachment, state, source)
        } catch (failure: Exception) {
            state.remove(attachment)
            DebugOperation.rejected(debugFailure("debug.provider", failure.message ?: failure.javaClass.simpleName))
        }
    }

    override fun command(command: DebugCommand): Result<DebugSnapshot> {
        val selection = state.validate(command)
        if (selection is Result.Failure) return selection
        val attachment = (selection as Result.Success).value
        return when (val result = sdk.command(command)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val mapped = source.project(result.value)
                val accepted = state.accept(attachment, mapped)
                if (accepted is Result.Failure) {
                    accepted
                } else {
                    if (command.action == "detach") state.remove(attachment)
                    Result.success(mapped)
                }
            }
        }
    }

    override fun observe(session: DebugSessionRef): Operation<DebugSnapshot> = when (val selected = state.observation(session)) {
        is Result.Failure -> DebugOperation.rejected(selected)
        is Result.Success -> try {
            DebugObservationOperation(sdk.observe(session), selected.value, state, source)
        } catch (failure: Exception) {
            DebugOperation.rejected(debugFailure("debug.provider", failure.message ?: failure.javaClass.simpleName))
        }
    }

    override fun currentSession(run: RunRef): Result<DebugSessionRef> = state.currentSession(run)

    override fun detach(run: RunRef): Result<Unit> = when (val selection = state.active(run)) {
        is Result.Failure -> selection
        is Result.Success -> sdk.detach(run).also { result ->
            if (result is Result.Success) state.remove(selection.value)
        }
    }
}
