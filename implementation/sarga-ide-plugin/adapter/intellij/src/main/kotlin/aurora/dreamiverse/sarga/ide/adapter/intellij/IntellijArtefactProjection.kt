package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineReceiptLineage

/** Presents SDK projections and reopens exact child receipts in the IDE. */
internal class IntellijArtefactProjection(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun open(
        artefact: ArtefactView,
        inventory: List<ArtefactRef>,
    ) {
        val ref = artefact.ref
        val kinds =
            buildList {
                if (ref.format in setOf("sarga-plan", "compiled-plan", "sarga-plan-archive")) {
                    add("planDeclarations" to "Plan declarations")
                }
                if (ref.format in setOf("jvm-class-archive", "sarga-plan-archive")) add("jvmApi" to "Public JVM API")
                if (artefact.entries.isNotEmpty()) add("related" to "Open related package output")
                add("nativeInventory" to "Native inventory")
                add("previewCapabilities" to "Preview capabilities")
            }
        val (kind, title) = requests.choose("Inspect Saved SDK Receipt", kinds) { it.second } ?: return
        if (kind == "related") {
            val output =
                requests.choose("Related Package Output", artefact.entries) {
                    "${it.format} · ${it.uri.path.trimEnd('/').substringAfterLast('/')} · ${it.receiptId}"
                }
            if (output != null) displayReceipt(output.format, output)
        } else {
            showPages(ref, kind, title, inventory)
        }
    }

    private suspend fun showPages(
        ref: ArtefactRef,
        kind: String,
        title: String,
        inventory: List<ArtefactRef>,
    ) {
        var cursor: String? = null
        var revision: String? = null
        val seen = mutableSetOf<String>()
        do {
            val query = ArtefactProjectionQuery(ref, kind, cursor = cursor)
            val result =
                requests.query<ArtefactView>(
                    query,
                    SargaWorkflowServer::projectArtefact,
                )
            check(result.ref == ref) { "Sarga returned a different receipt. Open Results again." }
            val view = result.projection
            if (view == null) {
                check(cursor == null) { "The saved projection changed. Open Results again." }
                views.show(
                    title,
                    IntellijEvidenceViews.describe(result.ref, result.metadata, result.diagnostics, result.entries),
                )
                return
            }
            check(
                view.kind == query.kind && view.version == query.version &&
                    (revision == null || revision == view.revision),
            ) {
                "The saved projection changed. Open Results again."
            }
            revision = view.revision
            views.show(title, wireJson.toJson(view))
            val nextPage = "Next page"
            val choices =
                buildMap {
                    for (item in view.items) {
                        val child =
                            inventory.firstOrNull {
                                it.receiptId == item.relatedReceiptId &&
                                    (item.digest == null || it.identity == item.digest)
                            }
                        if (child != null && child.receiptId != ref.receiptId) put("Open ${item.id}", child)
                    }
                }
            val commands = choices.keys.toList() + listOfNotNull(nextPage.takeIf { view.nextCursor != null })
            val next = if (commands.isEmpty()) null else requests.choose("SDK Projection", commands) { it }
            choices[next]?.let { displayReceipt(next.orEmpty(), it) }
            cursor = view.nextCursor.takeIf { next == nextPage }
            check(cursor == null || seen.add(cursor)) { "Sarga repeated a projection page. Open Results again." }
        } while (cursor != null)
    }

    suspend fun openPipelineReceipt(lineage: List<PipelineReceiptLineage>) {
        if (lineage.isEmpty()) return
        val selected =
            requests.choose("Open Pipeline Stage Receipt", lineage) { item ->
                "${item.stageId} · ${item.outputId} · ${item.receipt.receiptId} · ${item.receipt.identity}"
            } ?: return
        displayReceipt(selected.outputId, selected.receipt)
    }

    private suspend fun displayReceipt(
        title: String,
        ref: ArtefactRef,
    ) {
        val detail = reopen(ref)
        views.show(title, IntellijEvidenceViews.describeReceipt(detail))
    }

    suspend fun reopen(ref: ArtefactRef): ArtefactView =
        requests.query<ArtefactView>(ref, SargaWorkflowServer::artefact).also { current ->
            check(current.ref == ref) { "Sarga returned a different receipt. Open Results again." }
        }
}
