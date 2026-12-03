package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries available operations and reasons or prerequisites for unavailable operations. */
data class CapabilitySet(
    val available: Set<String>,
    val unavailable: Map<String, Diagnostic>,
    val revision: String,
    val editActions: List<EditActionAvailability> = emptyList(),
)

data class EditActionAvailability(
    val kind: String,
    val state: String,
    val prerequisites: List<Diagnostic>,
)
