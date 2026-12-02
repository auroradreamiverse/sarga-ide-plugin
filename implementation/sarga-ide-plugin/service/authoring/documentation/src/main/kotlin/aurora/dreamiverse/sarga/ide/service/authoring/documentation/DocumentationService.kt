package aurora.dreamiverse.sarga.ide.service.authoring.documentation

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ExampleRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

class DocumentationService(private val language: SdkLanguageAccess) : DocumentationPort {
    private val catalogues = DocumentationIndex()

    override fun search(query: DocQuery): Result<Page<DocumentationEntry>> {
        if (query.reference?.isBlank() == true || query.search?.isBlank() == true || query.cursor?.isBlank() == true) {
            return invalid("Choose a non-empty reference, search term or continuation.")
        }
        catalogues.read(query)?.let { return Result.success(it) }
        return when (val result = language.docs(query)) {
            is Result.Failure -> result
            is Result.Success -> {
                val page = result.value
                if (page.revision.isBlank() || page.next?.isBlank() == true || page.items.any { it.id.isBlank() } ||
                    page.items.distinctBy(DocumentationEntry::id).size != page.items.size) {
                    return invalid("The SDK returned invalid documentation identities or revision.")
                }
                val matching = page.copy(items = page.items.map { entry ->
                    entry.copy(examples = entry.examples.filter { it.target == query.target && it.dialect == query.target.dialect })
                })
                catalogues.put(query, matching)
                Result.success(matching)
            }
        }
    }

    override fun open(query: DocQuery): Result<DocumentationEntry> {
        val reference = query.reference?.takeIf(String::isNotBlank) ?: return invalid("Select a documentation reference.")
        return find(query, "No documentation entry matches $reference.") { page ->
            page.items.firstOrNull { it.id == reference }
        }
    }

    override fun example(query: DocQuery, id: String): Result<ExampleRef> {
        if (id.isBlank()) return invalid("Select a documentation example.")
        return find(query, "No compatible example matches $id.") { page ->
            page.items.asSequence()
                .filter { query.reference == null || query.reference == it.id }
                .flatMap { it.examples.asSequence() }
                .firstOrNull { it.id == id }
        }
    }

    override fun browse(request: DocumentationViewRequest): Operation<DocumentationView> = language.browseDocs(request)

    override fun closeView(view: DocumentationView): Result<Unit> = language.closeDocs(view)

    override fun invalidate(target: TargetRef) = catalogues.invalidate(target)

    private fun <T> find(query: DocQuery, missing: String, select: (Page<DocumentationEntry>) -> T?): Result<T> {
        val seen = hashSetOf<String?>()
        var revision: String? = null
        var cursor = query.cursor
        do {
            if (!seen.add(cursor)) return invalid("The SDK repeated a documentation continuation.")
            val page = when (val result = search(query.copy(cursor = cursor))) {
                is Result.Failure -> return result
                is Result.Success -> result.value
            }
            if (revision != null && page.revision != revision) {
                return invalid("Documentation changed during lookup. Request the entry again.")
            }
            revision = page.revision
            val selected = select(page)
            if (selected != null) return Result.success(selected)
            cursor = page.next
        } while (cursor != null)
        return Result.failure(listOf(Diagnostic("documentation.missing", "warning", missing, null, null, null)))
    }

    private fun invalid(message: String): Result.Failure =
        Result.Failure(listOf(Diagnostic("documentation.invalid", "error", message, null, null, null)))
}
