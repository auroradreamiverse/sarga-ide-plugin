package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

internal suspend fun readSavedArtefacts(
    requests: IntellijRequests,
    target: TargetRef,
    format: String? = null,
): List<ArtefactView> = readScopedArtefacts(requests, ArtefactQuery(target, format, null, null))

internal suspend fun readScopedArtefacts(requests: IntellijRequests, selection: ArtefactQuery): List<ArtefactView> =
    buildList {
        val visited = mutableSetOf<String>()
        var revision: String? = null
        var cursor = selection.cursor
        cursor?.let(visited::add)
        do {
            val query = selection.copy(cursor = cursor)
            val page = requests.query<Page<ArtefactView>>(query, SargaWorkflowServer::artefacts)
            if (revision == null) revision = page.revision
            check(page.revision == revision) { "The Sarga receipt inventory changed. Open the selection again." }
            addAll(page.items)
            cursor = page.next
            check(cursor == null || visited.add(cursor)) { "The SDK returned the same artefact page twice." }
        } while (cursor != null)
    }

internal fun ArtefactView.isAvailable(): Boolean = metadata["availability"]?.let { it == "current" } ?: true
