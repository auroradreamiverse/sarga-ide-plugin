package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView

/** Presents SDK projections and reopens exact child receipts in the IDE. */
internal class IntellijArtefactProjection(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun open(
        ref: ArtefactRef,
        inventory: List<ArtefactRef>,
    ) {
        val kinds =
            buildList {
                if (ref.format in setOf("sarga-plan", "compiled-plan", "sarga-plan-archive")) {
                    add("planDeclarations" to "Plan declarations")
                }
                if (ref.format in setOf("jvm-class-archive", "sarga-plan-archive")) add("jvmApi" to "Public JVM API")
                add("nativeInventory" to "Native inventory")
                add("previewCapabilities" to "Preview capabilities")
            }
        val (kind, title) = requests.choose("Inspect Saved SDK Receipt", kinds) { it.second } ?: return
        var cursor: String? = null
        do {
            val result =
                requests.query<ArtefactView>(
                    ArtefactProjectionQuery(ref, kind, cursor = cursor),
                    SargaWorkflowServer::projectArtefact,
                )
            val view = result.projection
            if (view == null) {
                views.show(
                    title,
                    IntellijEvidenceViews.describe(result.ref, result.metadata, result.diagnostics, result.entries),
                )
                return
            }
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
            choices[next]?.let { child ->
                val detail = requests.query<ArtefactView>(child, SargaWorkflowServer::artefact)
                views.show(next.orEmpty(), detail.representation ?: wireJson.toJson(detail))
            }
            cursor = view.nextCursor.takeIf { next == nextPage }
        } while (cursor != null)
    }
}
