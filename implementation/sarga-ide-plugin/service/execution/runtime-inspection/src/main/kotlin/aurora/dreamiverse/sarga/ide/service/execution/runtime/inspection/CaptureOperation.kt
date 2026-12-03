package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import java.util.UUID
import java.util.stream.Stream

internal class CaptureOperation(
    private val native: Operation<RuntimeCapture>,
    private val request: CaptureRequest,
) : Operation<RuntimeCapture> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<RuntimeCapture>> = native.events().map { event ->
        val terminal = event.terminal
        val value = (terminal as? Result.Success)?.value ?: event.snapshot
        if (event.operationId != id || (value != null && !matches(value))) {
            val failure = inspectionFailure("inspection.capture-mismatch", "The returned evidence belongs to another capture or context.")
            event.copy(
                operationId = id,
                phase = OperationPhase.FAILED,
                outputs = emptyList(),
                diagnostics = event.diagnostics + failure.diagnostics,
                terminal = failure.takeIf { terminal != null },
                snapshot = null,
            )
        } else {
            event.copy(outputs = event.outputs.filter {
                it.target == request.query.run.build.target && it.producer == id && it.uri.isAbsolute && it.identity.isNotBlank()
            })
        }
    }

    private fun matches(capture: RuntimeCapture): Boolean =
        validCapture(capture) && capture.run == request.query.run && capture.kind == request.kind &&
            (request.query.world == null || request.query.world == capture.world) &&
            (request.query.entity == null || request.query.entity == capture.entity) &&
            (request.query.observedAt == null || request.query.observedAt == capture.observationSequence) &&
            (request.reviewedObservation?.revision?.let { it == capture.observationRevision } != false) &&
            capture.artefact.producer == id

    companion object {
        fun rejected(result: Result.Failure): Operation<RuntimeCapture> = object : Operation<RuntimeCapture> {
            override val id: String = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<RuntimeCapture>> = Stream.of(
                OperationEvent(id, 0, "capture", OperationPhase.FAILED, null, emptyList(), result.diagnostics, result),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
