package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.vfs.VirtualFile

/** Presents SDK delivery choices, exact export review and provider evidence. */
internal class IntellijDelivery(
    private val projects: IntellijProjectActions,
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun open(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val channels = requests.query<List<DeliveryChannel>>(target, SargaWorkflowServer::channels)
        val channel =
            requests.choose("Distribution Channel", channels) { entry ->
                (
                    listOf(entry.label, entry.destination?.toString() ?: entry.kind) +
                        entry.formats + entry.prerequisites.map { it.message }
                ).joinToString(" · ")
            } ?: return
        if (channel.prerequisites.isNotEmpty()) {
            views.show(channel.label, channel.prerequisites.joinToString("\n") { it.message })
        } else {
            review(target, channel)
        }
    }

    private suspend fun review(
        target: TargetRef,
        channel: DeliveryChannel,
    ) {
        val selection = chooseDelivery(target, channel) ?: return
        val plan = requests.query<DeliveryPlan>(selection, SargaWorkflowServer::prepareDelivery)
        val details = deliveryDetails(plan)
        views.show("Delivery Review", (listOf(details) + plan.diagnostics.map { it.message }).joinToString("\n"))
        if ("submit" in plan.channel.capabilities.available && plan.diagnostics.none { it.severity == "error" }) {
            submitDelivery(plan, details)
        }
    }

    private suspend fun chooseDelivery(
        target: TargetRef,
        channel: DeliveryChannel,
    ): DeliveryRequest? {
        val actions = channel.actions
        val action =
            when (actions.size) {
                0 -> null
                1 -> actions.single()
                else -> requests.choose("Delivery Action", actions) { it }
            }
        if (actions.isNotEmpty() && action == null) return null
        val refs =
            readSavedArtefacts(requests, target)
                .filter(ArtefactView::isAvailable)
                .filter { channel.variantId == null || it.metadata["variantId"] == channel.variantId }
                .map { it.ref }
                .filter { ref ->
                    (channel.formats.isEmpty() || ref.format in channel.formats) &&
                        (actions.isEmpty() || ref.receiptId != null)
                }
        val outputs =
            requests.chooseMultiple(
                "Select Delivery Outputs",
                refs,
            ) { "${it.format} · ${it.identity} · ${it.uri}" }
        return outputs.takeIf { it.isNotEmpty() }?.let { DeliveryRequest(target, channel.id, it, action) }
    }

    private fun deliveryDetails(plan: DeliveryPlan): String =
        buildList {
            add(plan.channel.destination?.toString() ?: plan.channel.label)
            plan.native?.let { add("Action · ${it.actionId} · Build variant · ${it.variantId}") }
            plan.request.outputs.forEachIndexed { index, ref ->
                val packageName =
                    plan.native
                        ?.packages
                        ?.get(index)
                        ?.artifactName
                add(listOfNotNull(packageName, ref.format, ref.uri, ref.identity, ref.receiptId).joinToString(" · "))
            }
        }.joinToString("\n")

    private suspend fun submitDelivery(
        plan: DeliveryPlan,
        details: String,
    ) {
        val workspace = plan.request.target.workspace
        val grant =
            requests.review(
                workspace,
                "delivery.submit",
                plan.approvalFingerprint,
                "Submit reviewed outputs?\n$details",
            )
                ?: return
        val receipt =
            requests.run<DeliveryReceipt>(
                "Submit Reviewed Outputs",
                Confirmed(plan, grant),
                send = SargaWorkflowServer::submitDelivery,
            )
        val pin = receipt.native
        val locations = listOfNotNull(receipt.receipt).plus(receipt.evidence).map { it.uri.toString() }
        val evidence =
            listOfNotNull(receipt.status, pin?.destination?.toString(), pin?.id, pin?.providerReceiptId) +
                locations + receipt.diagnostics.map { it.message }
        views.show("Delivery Receipt", evidence.joinToString("\n"))
    }
}
