package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID
import java.util.stream.Stream

internal class PipelineOperation(
    private val native: Operation<PipelineRun>,
    private val request: PipelineRequest,
    private val projector: PipelineProjection,
) : Operation<PipelineRun> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<PipelineRun>> {
        var sequence = -1L
        var previous = PipelineRun(null, request.pipeline, emptyMap(), emptyList(), emptyList())
        var rejected: Result.Failure? = null
        return native.events().map { event ->
            val validation = rejected ?: when {
                event.operationId != id || event.sequence <= sequence ->
                    pipelineFailure("pipeline.event-order", "The event belongs to a different or earlier pipeline operation.")
                else -> projector.apply(previous, event)
            }
            sequence = event.sequence
            when (validation) {
                is Result.Failure -> {
                    rejected = validation
                    event.copy(
                        operationId = id,
                        phase = OperationPhase.FAILED,
                        outputs = emptyList(),
                        diagnostics = event.diagnostics + validation.diagnostics,
                        terminal = validation.takeIf { event.terminal != null },
                        snapshot = null,
                    )
                }
                is Result.Success -> {
                    previous = validation.value
                    event.copy(
                        terminal = if (event.terminal is Result.Success) validation else event.terminal,
                        snapshot = validation.value,
                    )
                }
            }
        }
    }

    companion object {
        fun rejected(result: Result.Failure): Operation<PipelineRun> = object : Operation<PipelineRun> {
            override val id = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<PipelineRun>> = Stream.of(
                OperationEvent(id, 0, "pipeline", OperationPhase.FAILED, null, emptyList(), result.diagnostics, result),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
