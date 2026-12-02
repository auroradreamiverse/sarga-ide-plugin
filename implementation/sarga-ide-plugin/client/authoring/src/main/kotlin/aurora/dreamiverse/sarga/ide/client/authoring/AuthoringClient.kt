package aurora.dreamiverse.sarga.ide.client.authoring

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ExampleRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot

class AuthoringClient(
    private val analysis: AnalysisPort,
    completion: CompletionPort,
    private val docs: DocumentationPort,
) : AuthoringClientApi {
    private val completions = CompletionFlow(analysis, completion)

    override fun update(source: SourceSnapshot): Result<AnalysisResult> = analysis.update(source)

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> = analysis.navigate(query)

    override fun edit(query: SourceQuery): Result<EditPlan> = analysis.edit(query)

    override fun complete(source: SourceSnapshot, offset: Int): Result<CompletionResult> =
        completions.suggest(source, offset)

    override fun resolve(source: SourceSnapshot, offset: Int, id: String): Result<CompletionItem> =
        completions.resolve(source, offset, id)

    override fun search(query: DocQuery): Result<Page<DocumentationEntry>> = docs.search(query)

    override fun documentation(query: DocQuery): Result<DocumentationEntry> = docs.open(query)

    override fun example(query: DocQuery, id: String): Result<ExampleRef> = docs.example(query, id)

    override fun browse(request: DocumentationViewRequest): Operation<DocumentationView> = docs.browse(request)

    override fun closeView(view: DocumentationView): Result<Unit> = docs.closeView(view)

    override fun close(source: SourceSnapshot) = analysis.close(source)
}
