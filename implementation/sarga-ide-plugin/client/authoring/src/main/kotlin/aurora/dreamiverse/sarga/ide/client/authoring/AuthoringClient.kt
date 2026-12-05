package aurora.dreamiverse.sarga.ide.client.authoring

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot

class AuthoringClient(
    private val analysis: AnalysisPort,
    completion: CompletionPort,
) : AuthoringClientApi {
    private val completions = CompletionFlow(analysis, completion)

    override fun update(source: SourceSnapshot): Result<AnalysisResult> = analysis.update(source)

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> = analysis.navigate(query)

    override fun editContext(query: SourceQuery): Result<AnalysisResult> = analysis.editContext(query)

    override fun edit(query: SourceQuery): Result<EditPlan> = analysis.edit(query)

    override fun complete(source: SourceSnapshot, offset: Int): Result<CompletionResult> =
        completions.suggest(source, offset)

    override fun resolve(source: SourceSnapshot, offset: Int, id: String): Result<CompletionItem> =
        completions.resolve(source, offset, id)

    override fun close(source: SourceSnapshot) = analysis.close(source)
}
