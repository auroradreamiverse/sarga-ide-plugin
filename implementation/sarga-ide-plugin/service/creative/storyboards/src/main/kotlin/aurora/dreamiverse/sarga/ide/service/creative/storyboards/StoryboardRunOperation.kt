package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.util.UUID
import java.util.stream.Stream

internal class StoryboardRunOperation(
    private val native: Operation<List<ArtefactRef>>,
    private val target: TargetRef,
) : Operation<List<ArtefactRef>> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<List<ArtefactRef>>> {
        var sequence = -1L
        var rejected: Result.Failure? = null
        return native.events().map { event ->
            val finished = (event.terminal as? Result.Success)?.value.orEmpty()
            val refs = event.outputs + event.snapshot.orEmpty() + finished
            if (rejected == null && (event.operationId != id || event.sequence <= sequence ||
                    refs.any { !validRef(it) || it.target != target || it.producer != id })) {
                rejected = storyboardFailure("storyboard.run-output", "The storyboard output belongs to another operation or target.")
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

    companion object {
        fun rejected(failure: Result.Failure): Operation<List<ArtefactRef>> = object : Operation<List<ArtefactRef>> {
            override val id = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<List<ArtefactRef>>> = Stream.of(
                OperationEvent(id, 0, "storyboard.run", OperationPhase.FAILED, null, emptyList(), failure.diagnostics, failure),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
