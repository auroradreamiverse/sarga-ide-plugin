package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns editor annotations and diagnostics for one document revision. */
data class AnalysisResult(
    val source: SourceSnapshot,
    val diagnostics: List<Diagnostic>,
    val semanticTokens: List<SourceMatch>,
    val folds: List<Range>,
    val outline: List<SourceMatch>,
    val hints: List<SourceMatch>,
    val editCandidates: List<SourceEditCandidate> = emptyList(),
)
