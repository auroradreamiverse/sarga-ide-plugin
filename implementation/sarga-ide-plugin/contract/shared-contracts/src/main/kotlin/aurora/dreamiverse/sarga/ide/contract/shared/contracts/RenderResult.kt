package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies produced frames and missing intervals for the exact request. */
data class RenderResult(
    val request: MediaRequest,
    val outputs: List<ArtefactRef>,
    val missingFrames: List<Long>,
    val diagnostics: List<Diagnostic>,
    /** Exact native outcomes for the selected intervals. */
    val frameOutcomes: List<MediaFrameOutcome> = emptyList(),
)
