package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID
import java.util.stream.Stream

internal class BuildOperation(
    private val request: BuildRequest,
    private val native: Operation<BuildOutput>,
    private val route: BuildRoute,
) : Operation<BuildOutput> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<BuildOutput>> = native.events().map { event ->
        val verified = event.outputs.filter { route.owns(request, id, it) }
        val terminal = event.terminal
        val outcome = if (terminal is Result.Success) route.validateOutput(request, id, terminal.value) else terminal
        val rejected = outcome is Result.Failure && terminal is Result.Success
        event.copy(
            phase = if (rejected) OperationPhase.FAILED else event.phase,
            outputs = verified,
            diagnostics = if (rejected) event.diagnostics + outcome.diagnostics else event.diagnostics,
            terminal = outcome,
        )
    }

    companion object {
        fun rejected(action: String, result: Result.Failure): Operation<BuildOutput> = object : Operation<BuildOutput> {
            override val id: String = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<BuildOutput>> = Stream.of(
                OperationEvent(id, 0, action, OperationPhase.FAILED, null, emptyList(), result.diagnostics, result),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
