package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan

/** Checks the exact open editor document, including the caret's UTF-16 boundaries. */
internal class LspActionSources(
    private val documents: LspDocuments,
    private val workspaces: SargaWorkspaceService,
) {
    fun resolve(selection: ActionContextSource): Result<ResolvedActionSource> {
        val selected = selection.uri?.let(documents::get)
        val range = selection.range
        return if (selected == null || range == null) {
            stale()
        } else if (selection.version == selected.version && selected.positions.range(range) != null) {
            val span = SourceSpan(workspaces.sourceUri(selected.uri), selected.version.toLong(), range)
            Result.success(ResolvedActionSource(selected, span))
        } else {
            stale()
        }
    }

    private fun stale(): Result.Failure =
        workspaceFailure("actions.source-stale", "Select a valid range in the current open source.")
}

internal data class ResolvedActionSource(
    val document: LspDocument,
    val span: SourceSpan,
)
