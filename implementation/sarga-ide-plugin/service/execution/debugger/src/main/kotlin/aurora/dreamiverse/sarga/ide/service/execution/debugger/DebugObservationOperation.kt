package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.stream.Stream

/** Projects the native event stream without retaining a second history for a running session. */
internal class DebugObservationOperation(
    private val native: Operation<DebugSnapshot>,
    private val attachment: DebugAttachment,
    private val state: DebugSessions,
    private val source: DebugSourceMapper,
) : Operation<DebugSnapshot> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<DebugSnapshot>> = native.events().map(::project)

    private fun project(event: OperationEvent<DebugSnapshot>): OperationEvent<DebugSnapshot> {
        if (event.operationId != id) {
            return failure(event, debugFailure("debug.event-mismatch", "The observation belongs to another operation."))
        }
        val terminal = event.terminal
        if (terminal is Result.Failure) return event.copy(snapshot = null)
        val snapshot = (terminal as? Result.Success)?.value ?: event.snapshot ?: return event
        return when (val accepted = state.observe(attachment, source.project(snapshot))) {
            is Result.Failure -> failure(event, accepted)
            is Result.Success -> {
                val value = accepted.value
                if (terminal != null && value == null) {
                    failure(event, debugFailure("debug.stale-scope", "The session ended with an obsolete debugger snapshot."))
                } else {
                    if (terminal != null && value?.checkpoint?.kind in setOf("terminated", "detached")) {
                        state.remove(attachment)
                    }
                    event.copy(
                        snapshot = value.takeIf { terminal == null },
                        terminal = value?.takeIf { terminal != null }?.let { Result.success(it) },
                    )
                }
            }
        }
    }

    private fun failure(event: OperationEvent<DebugSnapshot>, result: Result.Failure): OperationEvent<DebugSnapshot> {
        runCatching { native.cancel() }
        return event.copy(operationId = id, phase = OperationPhase.FAILED, diagnostics = event.diagnostics + result.diagnostics,
            terminal = result, snapshot = null)
    }
}
