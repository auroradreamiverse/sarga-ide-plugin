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
    fun update(
        event: OperationEvent<RunSession>,
        plan: LaunchPlan,
    ): Result<Unit> {
        val previous = sessions[event.operationId]
        val session =
            if (previous != null && previous.sequence >= event.sequence) {
                null
            } else {
                (event.terminal as? Result.Success)?.value ?: event.snapshot
                    ?: previous
                        ?.session
                        ?.takeIf { event.terminal is Result.Failure }
                        ?.copy(phase = event.phase, liveLogs = emptyList())
            }
        return when {
            session == null -> {
                Result.success(Unit)
            }

            !validSession(session, event, plan) || changedInstallation(previous, session) -> {
                runFailure("run.session-mismatch", "The provider returned a different run, destination or artefact.")
            }

            else -> {
                sessions[event.operationId] = RecordedRun(event.sequence, session)
                Result.success(Unit)
            }
        }
    }

    private fun changedInstallation(
        previous: RecordedRun?,
        session: RunSession,
    ): Boolean = previous?.session?.installation?.let { installed -> installed != session.installation } == true

    private fun validSession(
        session: RunSession,
        event: OperationEvent<RunSession>,
        plan: LaunchPlan,
    ): Boolean {
        val ownedSession = session.id == event.operationId && session.launch == plan && session.phase == event.phase
        val ownedOutputs =
            (session.logs + session.outputs).all {
                it.target == plan.request.target && it.producer == session.id
            }
        return ownedSession && ownedOutputs && validRoles(session, plan) && validInstallation(session, plan)
    }

    private fun validInstallation(
        session: RunSession,
        plan: LaunchPlan,
    ): Boolean {
        val installed = session.installation ?: return true
        val request = plan.request
        val sameBuild =
            plan.resolvedBuild?.let {
                installed.buildReceiptId == it.receiptId && installed.inputDigest == it.identity
            } ==
                true
        val sameEntry = request.entry == null || installed.entryId == request.entry
        val sameRole = request.roles.isEmpty() || installed.roleId in request.roles
        val sameReceipt =
            installed.receiptId == session.installReceiptId && installed.destinationId == plan.destination.id
        return sameBuild && sameReceipt && sameEntry && sameRole
    }

    private fun validRoles(
        session: RunSession,
        plan: LaunchPlan,
    ): Boolean {
        val recorded = session.roles.isNotEmpty() || session.nativeState != null
        val unique = session.roles.distinctBy(RunRef::role).size == session.roles.size
        return recorded && unique && session.roles.all { matches(it, session.id, plan) }
    }

    private fun matches(
        role: RunRef,
        sessionId: String,
        plan: LaunchPlan,
    ): Boolean {
        val selected =
            role.id == sessionId && role.build == plan.resolvedBuild && role.destinationId == plan.destination.id
        val identified = role.role.isNotBlank() && role.processId.isNotBlank()
        val accepted = plan.request.roles.isEmpty() || role.role in plan.request.roles
        return selected && identified && accepted
    }

    @Synchronized
    fun read(run: RunRef): Result<RunSession> {
        val session = sessions[run.id]?.session?.takeIf { run in it.roles }
        return session?.let { Result.success(it) }
            ?: runFailure("run.unknown", "Select the exact recorded run and role.")
    }

    private data class RecordedRun(
        val sequence: Long,
        val session: RunSession,
    )
}

internal fun runFailure(
    code: String,
    message: String,
): Result.Failure = Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
