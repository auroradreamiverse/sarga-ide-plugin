package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.util.UUID
import java.util.stream.Stream

internal class AssetConversionOperation(
    private val native: Operation<AssetView>,
    private val target: TargetRef,
) : Operation<AssetView> {
    override val id: String get() = native.id

    override fun cancel(): Result<Unit> = native.cancel()

    override fun events(): Stream<OperationEvent<AssetView>> {
        var sequence = -1L
        var rejected: Result.Failure? = null
        return native.events().map { event ->
            val converted = (event.terminal as? Result.Success)?.value
            val authenticated = event.operationId == id && event.sequence > sequence &&
                listOfNotNull(event.snapshot, converted).all { inScope(it, target) && it.asset.producer == id } &&
                event.outputs.all { validAsset(it) && it.target == target && it.producer == id }
            sequence = event.sequence
            if (!authenticated && rejected == null) {
                rejected = assetFailure("asset.conversion-output", "The returned conversion evidence belongs to another operation or target.")
            }
            val issue = rejected
            if (issue == null) event else event.copy(
                operationId = id,
                phase = OperationPhase.FAILED,
                outputs = emptyList(),
                diagnostics = event.diagnostics + issue.diagnostics,
                terminal = issue.takeIf { event.terminal != null },
                snapshot = null,
            )
        }
    }

    companion object {
        fun rejected(failure: Result.Failure): Operation<AssetView> = object : Operation<AssetView> {
            override val id = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<AssetView>> = Stream.of(
                OperationEvent(id, 0, "asset.convert", OperationPhase.FAILED, null, emptyList(), failure.diagnostics, failure),
            )

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
    }
}
