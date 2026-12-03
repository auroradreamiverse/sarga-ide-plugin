package aurora.dreamiverse.sarga.ide.service.execution.run

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession

internal class RunSessions {
    private val sessions = mutableMapOf<String, RecordedRun>()

    @Synchronized
    fun update(event: OperationEvent<RunSession>, plan: LaunchPlan): Result<Unit> {
        val previous = sessions[event.operationId]
        if (previous != null && previous.sequence >= event.sequence) return Result.success(Unit)
        val session = (event.terminal as? Result.Success)?.value ?: event.snapshot
            ?: previous?.session?.takeIf { event.terminal is Result.Failure }
                ?.copy(phase = event.phase, liveLogs = emptyList())
            ?: return Result.success(Unit)
        if (session.id != event.operationId || session.launch != plan || session.phase != event.phase ||
            session.roles.isEmpty() || session.roles.distinctBy(RunRef::role).size != session.roles.size ||
            session.roles.any { role ->
                role.id != session.id || role.build != plan.resolvedBuild || role.destinationId != plan.destination.id ||
                    role.role.isBlank() || role.processId.isBlank() ||
                    (plan.request.roles.isNotEmpty() && role.role !in plan.request.roles)
            } ||
            (session.logs + session.outputs).any { it.target != plan.request.target || it.producer != session.id }
        ) {
            return runFailure("run.session-mismatch", "The provider returned a different run, destination or artefact.")
        }
        sessions[event.operationId] = RecordedRun(event.sequence, session)
        return Result.success(Unit)
    }

    @Synchronized
    fun read(run: RunRef): Result<RunSession> {
        val session = sessions[run.id]?.session?.takeIf { run in it.roles }
        return session?.let { Result.success(it) }
            ?: runFailure("run.unknown", "Select the exact recorded run and role.")
    }

    private data class RecordedRun(val sequence: Long, val session: RunSession)
}

internal fun runFailure(code: String, message: String): Result.Failure =
    Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
