package aurora.dreamiverse.sarga.ide.service.authoring.documentation

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

internal class DocumentationIndex {
    private val pages = mutableMapOf<DocQuery, Page<DocumentationEntry>>()

    @Synchronized
    fun read(query: DocQuery): Page<DocumentationEntry>? = pages[query]

    @Synchronized
    fun put(query: DocQuery, page: Page<DocumentationEntry>) {
        pages.entries.removeIf { (previous, result) ->
            previous.target == query.target && result.revision != page.revision
        }
        pages[query] = page
    }

    @Synchronized
    fun invalidate(target: TargetRef) {
        pages.keys.removeIf { it.target == target }
    }
}
