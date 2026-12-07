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

/** Validates the selected SDK’s authoring results against the current editor snapshots. */
class AnalysisService(
    private val language: SdkLanguageAccess,
) : AnalysisPort {
    private val snapshots = DocumentSnapshots()
    private val edits = EditValidator()

    override fun update(source: SourceSnapshot): Result<AnalysisResult> {
        val replaced = snapshots.replace(source)
        if (replaced is Result.Failure) return replaced
        return evaluate(source, { language.analyse(source) }) { result -> validateAnalysis(source, result, snapshots) }
    }

    override fun symbols(
        source: SourceSnapshot,
        offset: Int,
        catalogueModules: Map<String, String>,
    ): Result<SemanticContext> {
        if (!source.text.containsOffset(offset)) return invalidPosition()
        return evaluate(source, { language.symbols(source, offset, catalogueModules) }) { context ->
            edits.validateSymbols(source, offset, context, snapshots)
        }
    }

    override fun navigate(query: SourceQuery): Result<Page<SourceMatch>> {
        if (!validQuery(query)) return invalidPosition()
        val source = query.source
        val scoped = query.copy(relatedDocuments = snapshots.relatedTo(source))
        return if (query.savedSourceDigest != null && query.action == "workspaceSymbols") {
            val result = language.navigate(scoped)
            if (snapshots.read(source.target.workspace, source.uri) != null) stale() else result
        } else {
            evaluate(source, { language.navigate(scoped) }) { page ->
                Result.success(
                    page.copy(
                        items =
                            page.items.filter { match ->
                                snapshots.matches(source.target.workspace, match.source) &&
                                    match.invocationRanges.all { snapshots.matches(source.target.workspace, it) }
                            },
                    ),
                )
            }
        }
    }

    override fun editContext(query: SourceQuery): Result<AnalysisResult> {
        if (!validQuery(query)) return invalidPosition()
        val source = query.source
        val peers = snapshots.relatedTo(source)
        return evaluate(source, { language.analyse(source, peers) }) { result ->
            validateAnalysis(source, result, snapshots)
        }
    }

    override fun edit(query: SourceQuery): Result<EditPlan> {
        if (!validQuery(query)) return invalidPosition()
        val source = query.source
        val scoped = query.copy(relatedDocuments = snapshots.relatedTo(source))
        return evaluate(source, { language.edit(scoped) }) { plan ->
            edits.validateReview(source.target, plan, snapshots)
        }
    }

    override fun close(source: SourceSnapshot) = snapshots.remove(source)

    private fun <T> evaluate(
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

    private fun invalidPosition(): Result.Failure =
        analysisFailure("analysis.position", "Choose an offset or selection within the current document.")
}

internal fun validateAnalysis(
    source: SourceSnapshot,
    result: AnalysisResult,
    snapshots: DocumentSnapshots,
): Result<AnalysisResult> {
    val annotations = result.semanticTokens + result.outline + result.hints
    val outlineExtents = result.outline.mapNotNull(SourceMatch::declaration)
    val spans =
        result.diagnostics.mapNotNull { it.authored } + annotations.map { it.source } +
            result.editCandidates.map { it.source } + outlineExtents
    if (result.source != source ||
        result.folds.any { !source.text.containsRange(it) } ||
        spans.any { !snapshots.matches(source.target.workspace, it) }
    ) {
        return invalidAnalysisResult()
    }
    return Result.success(result)
}

internal fun invalidAnalysisResult(): Result.Failure =
    analysisFailure(
        "analysis.invalid-result",
        "The SDK returned annotations for a different source revision or invalid ranges.",
    )
