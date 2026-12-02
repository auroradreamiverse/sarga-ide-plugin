package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes the compared artefacts, observations and comparison limits. */
data class ComparisonView(
    val before: ArtefactRef,
    val after: ArtefactRef,
    val differences: Map<String, String>,
    val diagnostics: List<Diagnostic>,
)
