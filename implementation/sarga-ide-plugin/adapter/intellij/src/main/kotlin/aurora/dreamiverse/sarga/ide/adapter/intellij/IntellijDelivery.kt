package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/** Presents SDK delivery choices, exact export review and provider evidence. */
@Service(Service.Level.PROJECT)
internal class IntellijDelivery(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val storage get() = PropertiesComponent.getInstance(project)

    suspend fun contextual(evidence: IntellijEvidenceChoice) {
        val selection = checkNotNull(evidence.delivery) { "Select the exact package and delivery destination." }
        val channel = checkNotNull(evidence.deliveryChannel) { "Select a compatible SDK channel." }
        val manual = channel.kind == "local-review"
        val files =
            selection.outputs.firstOrNull() == evidence.ref &&
                selection.outputs.drop(1).all {
                    manual && it.target == selection.target && it.format == "sarga-delivery-manifest"
                }
        val compatible = manual || (selection.actionId in channel.actions && evidence.ref.format in channel.formats)
        check(
            files && selection.target == evidence.ref.target && selection.target == channel.target &&
                selection.channelId == channel.id && compatible && evidence.ref.receiptId != null,
        ) { "The saved package or delivery choice changed. Open the current Results action." }
        review(selection, channel)
    }

    private suspend fun review(
        selection: DeliveryRequest,
        channel: DeliveryChannel,
    ) {
        val plan = requests.query<DeliveryPlan>(selection, SargaWorkflowServer::prepareDelivery)
        val planned = plan.channel
        check(
            plan.request == selection && planned.id == channel.id && planned.target == channel.target &&
                planned.destination == channel.destination && planned.kind == channel.kind &&
                planned.capabilities.revision == channel.capabilities.revision &&
                (channel.requirementsRevision == null || planned.requirementsRevision == channel.requirementsRevision),
        ) { "Sarga returned a different delivery selection. Review the current channel." }
        val details = deliveryDetails(plan)
        val description = (listOf(details) + plan.diagnostics.map { it.description() }).joinToString("\n")
        val verified = plan.diagnostics.none { it.severity == "error" }
        if (verified && plan.channel.kind == "local-review") {
            showManualHandoff(requests, views, plan, description)
        } else {
            views.show("Delivery Review", description)
            if (verified && "submit" in plan.channel.capabilities.available) submitDelivery(plan, details)
        }
    }

    private fun deliveryDetails(plan: DeliveryPlan): String =
        buildList {
            add(plan.channel.label)
            plan.channel.destination?.let { add(it.toString()) }
            val platforms = plan.request.outputs.mapNotNull { it.launch?.platform }
            platforms.distinct().forEach { add("Platform · $it") }
            plan.native?.let { add("Action · ${it.actionId} · Build variant · ${it.variantId}") }
            plan.request.outputs.forEachIndexed { index, ref ->
                val packageName =
                    plan.native
                        ?.packages
                        ?.get(index)
                        ?.artifactName
                add(listOfNotNull(packageName, ref.format, ref.uri, ref.identity, ref.receiptId).joinToString(" · "))
            }
            plan.native?.packageManifests.orEmpty().forEach { manifest ->
                val identity = manifest.identity
                add("")
                add("${manifest.kind} · ${identity.clientId} · Build ${identity.buildId} · Version ${identity.version}")
                add("Manifest · ${manifest.receiptId} · ${manifest.digest}")
                manifest.base?.let { base ->
                    val build = base.identity
                    add("Base · ${build.clientId} · Build ${build.buildId} · Version ${build.version}")
                    add("Base receipt · ${base.receiptId} · ${checkNotNull(manifest.baseDigest)}")
                }
                manifest.content.forEach { entry ->
                    add("Chunk ${entry.chunkId} · ${entry.byteSize} bytes · ${entry.receiptId} · ${entry.digest}")
                    if (entry.dependencies.isNotEmpty()) add("Dependencies · ${entry.dependencies.joinToString(", ")}")
                }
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
        show(receipt)
    }

    fun hasStatus(ref: ArtefactRef): Boolean = receiptsForPackage(ref).isNotEmpty()

    suspend fun statusForPackage(ref: ArtefactRef) {
        val target = checkNotNull(ref.target) { "Select a saved package with its owning target." }
        val choices = receiptsForPackage(ref)
        check(choices.isNotEmpty()) { "This saved package has no retained delivery receipt." }
        val selected =
            if (choices.size == 1) {
                choices.single()
            } else {
                requests.choose("Delivery Receipts for This Package", choices) { receipt ->
                    listOfNotNull(receipt.plan.channel.label, receipt.status, receipt.native?.id).joinToString(" · ")
                } ?: return
            }
        val status =
            requests.query<DeliveryReceipt>(
                DeliveryStatusSelection(target, selected),
                SargaWorkflowServer::deliveryStatus,
            )
        check(status.native?.id == selected.native?.id && matchesPackage(status, ref)) {
            "The provider returned a different delivery receipt."
        }
        show(status)
    }

    private fun receiptsForPackage(ref: ArtefactRef): List<DeliveryReceipt> =
        receipts().asReversed().filter { matchesPackage(it, ref) }

    private fun matchesPackage(
        receipt: DeliveryReceipt,
        ref: ArtefactRef,
    ): Boolean =
        ref.target?.let { target ->
            ref.receiptId != null && sameTarget(receipt.plan.request.target, target) &&
                receipt.plan.request.outputs.any {
                    it.receiptId == ref.receiptId && it.identity == ref.identity && it.uri == ref.uri &&
                        it.format == ref.format
                }
        } == true

    private suspend fun show(receipt: DeliveryReceipt) {
        val console = views.console("Sarga Delivery Receipt")
        val pin = receipt.native
        val summary = listOfNotNull(receipt.status, pin?.id, pin?.providerReceiptId, pin?.destination)
        console.print(summary.joinToString("\n", postfix = "\n"), ConsoleViewContentType.SYSTEM_OUTPUT)
        (listOfNotNull(receipt.receipt) + receipt.evidence).distinctBy { it.uri }.forEach { views.receipt(console, it) }
        receipt.diagnostics.forEach { diagnostic ->
            val channel =
                if (diagnostic.severity ==
                    "error"
                ) {
                    ConsoleViewContentType.ERROR_OUTPUT
                } else {
                    ConsoleViewContentType.NORMAL_OUTPUT
                }
            console.print("${diagnostic.code} · ${diagnostic.message}\n", channel)
        }
        remember(receipt)
    }

    @Synchronized
    private fun remember(receipt: DeliveryReceipt) {
        val id = receipt.native?.id ?: return
        val saved = receipts().filterNot { it.native?.id == id } + receipt
        storage.setValue(RECEIPTS, wireJson.toJson(saved))
    }

    private fun receipts(): List<DeliveryReceipt> =
        storage.getValue(RECEIPTS)?.let { decode<List<DeliveryReceipt>>(JsonParser.parseString(it)) }.orEmpty()

    private fun sameTarget(
        retained: TargetRef,
        current: TargetRef,
    ): Boolean =
        retained.workspace.root == current.workspace.root && retained.workspace.id == current.workspace.id &&
            retained.copy(workspace = current.workspace, graphFingerprint = current.graphFingerprint) == current

    private companion object {
        const val RECEIPTS = "sarga.deliveryReceipts"
    }
}

internal data class DeliveryStatusSelection(
    val target: TargetRef,
    val receipt: DeliveryReceipt,
)

private suspend fun showManualHandoff(
    requests: IntellijRequests,
    views: IntellijEvidenceViews,
    plan: DeliveryPlan,
    description: String,
) {
    val actions = linkedMapOf<String, suspend () -> Unit>()
    for (ref in plan.request.outputs) {
        val label = if (ref.format == "sarga-delivery-manifest") "Reveal Manifest" else "Reveal Package"
        val name = if (label in actions) "$label · ${ref.receiptId}" else label
        actions[name] = {
            val opened = requests.query<ArtefactView>(ref, SargaWorkflowServer::artefact)
            check(opened.ref == ref) { "Sarga returned a different saved package or manifest." }
            views.reveal(opened.ref.uri)
        }
    }
    views.show("Delivery Review", "Ready for manual handoff\n$description", actions)
}
