package aurora.dreamiverse.sarga.ide.adapter.intellij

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
    private val projects get() = project.service<IntellijProjectActions>()
    private val requests get() = project.service<IntellijRequests>()
    private val views get() = project.service<IntellijEvidenceViews>()
    private val storage get() = PropertiesComponent.getInstance(project)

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
        if (channel.prerequisites.any { it.severity == "error" }) {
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
        review(selection, channel)
    }

    suspend fun contextual(evidence: IntellijEvidenceChoice) {
        val selection = checkNotNull(evidence.delivery) { "Select the exact package and delivery destination." }
        val channel = checkNotNull(evidence.deliveryChannel) { "Select a compatible SDK channel." }
        check(
            selection.outputs == listOf(evidence.ref) && selection.target == evidence.ref.target &&
                selection.target == channel.target && selection.channelId == channel.id &&
                selection.actionId in channel.actions && evidence.ref.format in channel.formats &&
                evidence.ref.receiptId != null,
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
                planned.destination == channel.destination &&
                (channel.requirementsRevision == null || planned.requirementsRevision == channel.requirementsRevision),
        ) { "Sarga returned a different delivery selection. Review the current channel." }
        val details = deliveryDetails(plan)
        views.show("Delivery Review", (listOf(details) + plan.diagnostics.map { it.description() }).joinToString("\n"))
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
            ) { ref ->
                val fileName =
                    ref.uri.path
                        ?.trimEnd('/')
                        ?.substringAfterLast('/')
                        ?.takeIf(String::isNotBlank)
                listOfNotNull(fileName, ref.format, ref.receiptId ?: ref.identity, ref.uri).joinToString(" · ")
            }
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

    suspend fun status(file: VirtualFile?) {
        val target = projects.activeTarget(file) ?: return
        val retained = receipts().asReversed().filter { sameTarget(it.plan.request.target, target) }
        val selected =
            requests.choose("Retained Sarga Delivery", retained) { receipt ->
                listOfNotNull(
                    receipt.plan.channel.label,
                    receipt.status,
                    receipt.native?.destination,
                    receipt.native?.id,
                ).joinToString(" · ")
            } ?: return
        val status =
            requests.query<DeliveryReceipt>(
                DeliveryStatusSelection(target, selected),
                SargaWorkflowServer::deliveryStatus,
            )
        show(status)
    }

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
        retained.workspace.root == current.workspace.root &&
            retained.copy(workspace = current.workspace, graphFingerprint = current.graphFingerprint) == current

    private companion object {
        const val RECEIPTS = "sarga.deliveryReceipts"
    }
}

internal data class DeliveryStatusSelection(
    val target: TargetRef,
    val receipt: DeliveryReceipt,
)
