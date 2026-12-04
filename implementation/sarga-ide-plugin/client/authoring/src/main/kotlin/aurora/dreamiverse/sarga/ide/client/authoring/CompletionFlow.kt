package aurora.dreamiverse.sarga.ide.client.authoring

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot

/** Passes the current SDK symbol context to the catalogue for both suggestion and resolution. */
internal class CompletionFlow(
    private val analysis: AnalysisPort,
    private val completion: CompletionPort,
) {
    fun suggest(
        source: SourceSnapshot,
        offset: Int,
    ): Result<CompletionResult> =
        when (val context = symbols(source, offset)) {
            is Result.Failure -> context
            is Result.Success -> completion.complete(context.value)
        }

    fun resolve(
        source: SourceSnapshot,
        offset: Int,
        id: String,
    ): Result<CompletionItem> =
        when (val context = symbols(source, offset)) {
            is Result.Failure -> context
            is Result.Success -> completion.resolve(context.value, id)
        }

    private fun symbols(
        source: SourceSnapshot,
        offset: Int,
    ) = analysis.symbols(source, offset, completion.catalogueModules(source.target.dialect))
}
