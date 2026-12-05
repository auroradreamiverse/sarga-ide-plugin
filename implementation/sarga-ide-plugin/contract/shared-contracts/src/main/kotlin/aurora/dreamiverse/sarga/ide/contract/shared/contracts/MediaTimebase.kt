package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Duration of one unit in seconds on the SDK-reported timeline. */
data class MediaTimebase(
    /** Identity of the published SDK timeline. */
    val timelineId: String,
    /** Named frame, sample or tick unit. */
    val unit: String,
    /** Numerator of seconds per ordinal. */
    val numerator: Long,
    /** Denominator of seconds per ordinal. */
    val denominator: Long,
) {
    init {
        require(timelineId.isNotBlank() && unit in setOf("frames", "samples", "ticks"))
        require(numerator > 0 && denominator > 0)
    }
}

/** Half-open interval on a frame, sample or tick timeline. */
data class MediaRange(
    /** Named frame, sample or tick unit. */
    val unit: String,
    /** Inclusive first ordinal. */
    val start: Long,
    /** Exclusive end ordinal. */
    val endExclusive: Long,
) {
    init {
        require(unit in setOf("frames", "samples", "ticks") && (unit == "frames" || start >= 0) && endExclusive > start)
    }
}

/** Native result for a requested frame range, including the saved or reused receipt when available. */
data class MediaFrameOutcome(
    /** Exact requested interval. */
    val range: MediaRange,
    /** State reported by the render provider. */
    val state: String,
    /** Exact produced or reused output when available. */
    val receipt: ArtefactRef?,
    /** Diagnostics restricted to this outcome. */
    val diagnostics: List<Diagnostic>,
)
