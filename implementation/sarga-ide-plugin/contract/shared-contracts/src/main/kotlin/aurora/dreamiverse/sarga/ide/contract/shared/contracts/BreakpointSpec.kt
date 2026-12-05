package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Describes an authored breakpoint and its optional predicates. */
data class BreakpointSpec(
    val location: SourceSpan,
    val condition: String?,
    val hitCount: Int?,
    val logMessage: String?,
    val exception: String?,
)
