package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.jsonrpc.services.JsonSegment

/** Delivery extensions for both editors on the shared LSP connection. */
@JsonSegment("sarga")
internal class SargaDeliveryRequests(
    private val clients: SargaClientComposition,
    private val workspaces: SargaWorkspaceService,
    private val operations: WorkflowOperations,
) {
    @JsonRequest("delivery/channels")
    fun channels(request: TargetRef) = operations.read { delivery(request) { it.channels(request) } }

    @JsonRequest("delivery/prepare")
    fun prepareDelivery(request: DeliveryRequest) = operations.read { delivery(request.target) { it.prepare(request) } }

    @JsonRequest("delivery/submit")
    fun submitDelivery(request: WorkflowRequest<Confirmed<DeliveryPlan>>) =
        operations.run(request.progressToken, workspace = request.input.selection.request.target.workspace) {
            delivery(request.input.selection.request.target) {
                Result.success(it.submit(request.input.selection, request.input.grant))
            }
        }

    @JsonRequest("delivery/status")
    fun deliveryStatus(request: DeliveryStatusSelection) =
        operations.read {
            val retained = request.receipt.plan.request.target
            val selected = request.target
            val sameTarget =
                retained.copy(workspace = selected.workspace, graphFingerprint = selected.graphFingerprint) == selected
            if (retained.workspace.root != selected.workspace.root || !sameTarget) {
                workspaceFailure("delivery.target", "Select the original project and target of the delivery receipt.")
            } else {
                delivery(selected) { it.status(request.receipt) }
            }
        }

    private inline fun <T> delivery(
        ref: TargetRef,
        crossinline work: (DeliveryClientApi) -> Result<T>,
    ): Result<T> =
        when (val current = workspaces.requireTarget(ref)) {
            is Result.Failure -> current
            is Result.Success -> clients.useClients(current.value.ref) { work(it.delivery) }
        }
}

internal data class DeliveryStatusSelection(
    val target: TargetRef,
    val receipt: DeliveryReceipt,
)
