package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries available operations and reasons or prerequisites for unavailable operations. */
data class CapabilitySet(
    val available: Set<String>,
    val unavailable: Map<String, Diagnostic>,
    val revision: String,
    /** Native target facts scoped to the declarations used for discovery. */
    val gameTarget: PublishedGameTarget? = null,
)
