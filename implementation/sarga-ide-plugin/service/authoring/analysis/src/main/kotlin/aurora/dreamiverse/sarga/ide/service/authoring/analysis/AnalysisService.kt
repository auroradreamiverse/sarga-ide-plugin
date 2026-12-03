package aurora.dreamiverse.sarga.ide.service.authoring.analysis

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AnalysisResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot

class AnalysisService(private val language: SdkLanguageAccess) : AnalysisPort {
    private val snapshots = DocumentSnapshots()
    private val edits = EditValidator()

    override fun update(source: SourceSnapshot): Result<AnalysisResult> {
        val replaced = snapshots.replace(source)
        if (replaced is Result.Failure) return replaced
        return evaluate(source, { language.analyse(source) }) { result ->
            val annotations = result.semanticTokens + result.outline + result.hints
            val spans = result.diagnostics.mapNotNull { it.authored } + annotations.map { it.source }
            if (result.source != source || result.folds.any { !source.text.containsRange(it) } ||
                spans.any { !snapshots.matches(source.target.workspace, it) }) {
                invalid()
            } else {
                Result.success(result)
            }
        }
    }

    override fun symbols(source: SourceSnapshot, offset: Int): Result<SemanticContext> {
        if (!source.text.containsOffset(offset)) return invalidPosition()
        return evaluate(source, { language.symbols(source, offset) }) { context ->
            if (context.source != source || context.offset != offset) return@evaluate invalid()
            val validSymbols = context.symbols.filter { item ->
                val changes = listOfNotNull(item.edit) + item.additionalEdits
                item.placeholders.all(item.insertion::containsRange) &&
                    changes.all { it.span.uri == source.uri } &&
                    edits.validate(EditPlan(source.target, changes, emptyList()), snapshots) is Result.Success
            }
            Result.success(context.copy(symbols = validSymbols))
        }
    }

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> {
        if (!validQuery(query)) return invalidPosition()
        val source = query.source
        val scoped = query.copy(relatedDocuments = snapshots.relatedTo(source))
        return evaluate(source, { language.navigate(scoped) }) { page ->
            Result.success(page.copy(items = page.items.filter { snapshots.matches(source.target.workspace, it.source) }))
        }
    }

    override fun edit(query: SourceQuery): Result<EditPlan> {
        if (!validQuery(query)) return invalidPosition()
        val source = query.source
        val scoped = query.copy(relatedDocuments = snapshots.relatedTo(source))
        return evaluate(source, { language.edit(scoped) }) { plan ->
            if (plan.target == source.target) edits.validate(plan, snapshots) else invalid()
        }
    }

    override fun close(source: SourceSnapshot) = snapshots.remove(source)

    private inline fun <T> evaluate(
        source: SourceSnapshot,
        run: () -> Result<T>,
        validate: (T) -> Result<T>,
    ): Result<T> {
        if (!snapshots.accepts(source)) return stale()
        val result = run()
        return synchronized(snapshots) {
            if (!snapshots.accepts(source)) return@synchronized stale()
            when (result) {
                is Result.Success -> validate(result.value)
                is Result.Failure -> result
            }
        }
    }

    private fun validQuery(query: SourceQuery): Boolean =
        query.offset?.let(query.source.text::containsOffset) != false &&
            query.selection?.let(query.source.text::containsRange) != false

    private fun invalid(): Result.Failure =
        analysisFailure("analysis.invalid-result", "The SDK returned annotations for a different source revision or invalid ranges.")

    private fun invalidPosition(): Result.Failure =
        analysisFailure("analysis.position", "Choose an offset or selection within the current document.")
}
