package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID
import java.util.stream.Stream

internal class DeliveryOperation(
    private val native: Operation<DeliveryReceipt>,
    private val plan: DeliveryPlan,
    private val preflight: DeliveryPreflight,
) : Operation<DeliveryReceipt> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<DeliveryReceipt>> {
        var sequence = -1L
        var rejected: Result.Failure? = null
        return native.events().map { event ->
            val receipts = listOfNotNull(event.snapshot, (event.terminal as? Result.Success)?.value)
            if (rejected == null && (event.operationId != id || event.sequence <= sequence ||
                    event.outputs.any { !isEvidence(it) } || receipts.any { !matches(it) })) {
                rejected = deliveryFailure("delivery.receipt-mismatch", "The provider returned evidence for another delivery.")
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

    private fun matches(receipt: DeliveryReceipt): Boolean =
        preflight.identify(plan, receipt) is Result.Success &&
            receipt.receipt?.let { it.producer == id } != false && receipt.evidence.all(::isEvidence)

    private fun isEvidence(ref: ArtefactRef): Boolean =
        validOutput(ref) && ref.target == plan.request.target && (ref.producer == id || ref in plan.request.outputs)

    companion object {
        fun rejected(failure: Result.Failure): Operation<DeliveryReceipt> = object : Operation<DeliveryReceipt> {
            override val id = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<DeliveryReceipt>> = Stream.of(
                OperationEvent(id, 0, "delivery.submit", OperationPhase.FAILED, null, emptyList(), failure.diagnostics, failure),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
