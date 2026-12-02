package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Replaces the breakpoint set for one saved source revision. An empty set clears it. */
data class BreakpointUpdate(
    val source: Uri,
    val sourceFingerprint: String,
    val breakpoints: List<BreakpointSpec>,
)
