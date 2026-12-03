package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID
import java.util.stream.Stream

internal class MediaRenderOperation(
    private val native: Operation<RenderResult>,
    private val request: MediaRequest,
) : Operation<RenderResult> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<RenderResult>> {
        var sequence = -1L
        var rejected: Result.Failure? = null
        return native.events().map { event ->
            val reported = listOfNotNull(event.snapshot, (event.terminal as? Result.Success)?.value)
            if (rejected == null && (event.operationId != id || event.sequence <= sequence ||
                    reported.any { !valid(it) } || event.outputs.any { !owns(it) })) {
                rejected = mediaFailure("media.render-output", "The returned render evidence does not match the selected request.")
            }
            sequence = event.sequence
            val failure = rejected
            if (failure == null) event else event.copy(
                operationId = id,
                phase = OperationPhase.FAILED,
                outputs = emptyList(),
                diagnostics = event.diagnostics + failure.diagnostics,
                terminal = failure.takeIf { event.terminal != null },
                snapshot = null,
            )
        }
    }

    private fun valid(result: RenderResult): Boolean {
        val first = request.firstFrame
        val last = request.lastFrame
        return result.request == request && result.outputs.all(::owns) &&
            result.missingFrames.distinct().size == result.missingFrames.size &&
            (first == null || last == null || result.missingFrames.all { it in first..last }) &&
            result.frameOutcomes.all { frame ->
                frame.range.unit == "frames" &&
                    (first == null || frame.range.start >= first) &&
                    (last == null || frame.range.endExclusive - 1 <= last) &&
                    (frame.receipt == null || frame.receipt in result.outputs)
            }
    }

    private fun owns(ref: ArtefactRef): Boolean =
        validMediaRef(ref) && ref.target == request.target && ref.producer == id

    companion object {
        fun rejected(failure: Result.Failure): Operation<RenderResult> = object : Operation<RenderResult> {
            override val id = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<RenderResult>> = Stream.of(
                OperationEvent(id, 0, "media.render", OperationPhase.FAILED, null, emptyList(), failure.diagnostics, failure),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
