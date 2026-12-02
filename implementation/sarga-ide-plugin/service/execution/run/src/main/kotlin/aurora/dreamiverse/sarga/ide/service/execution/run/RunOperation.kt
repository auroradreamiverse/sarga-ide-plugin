package aurora.dreamiverse.sarga.ide.service.execution.run

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import java.util.UUID
import java.util.stream.Stream

internal class RunOperation(
    private val plan: LaunchPlan,
    private val native: Operation<RunSession>,
    private val sessions: RunSessions,
) : Operation<RunSession> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<RunSession>> = native.events().map { event ->
        val accepted = if (event.operationId == id) sessions.update(event, plan)
        else runFailure("run.event-mismatch", "The event belongs to a different launch operation.")
        when (accepted) {
            is Result.Success -> event
            is Result.Failure -> event.copy(
                operationId = id,
                phase = OperationPhase.FAILED,
                outputs = emptyList(),
                diagnostics = event.diagnostics + accepted.diagnostics,
                terminal = accepted.takeIf { event.terminal != null },
                snapshot = null,
            )
        }
    }

    companion object {
        fun rejected(result: Result.Failure): Operation<RunSession> = object : Operation<RunSession> {
            override val id: String = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<RunSession>> = Stream.of(
                OperationEvent(id, 0, "run", OperationPhase.FAILED, null, emptyList(), result.diagnostics, result),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
