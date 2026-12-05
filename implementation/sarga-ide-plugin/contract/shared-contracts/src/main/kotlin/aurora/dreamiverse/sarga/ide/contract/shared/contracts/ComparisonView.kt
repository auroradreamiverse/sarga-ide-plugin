package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Exposes the compared artefacts, observations and comparison limits.
 *
 * @property beforeRuntime Verified native observation reopened from the first trace, when available.
 * @property afterRuntime Verified native observation reopened from the second trace, when available.
 */
data class ComparisonView(
    val before: ArtefactRef,
    val after: ArtefactRef,
    val differences: Map<String, String>,
    val diagnostics: List<Diagnostic>,
    val beforeRuntime: RuntimeObservation? = null,
    val afterRuntime: RuntimeObservation? = null,
)
