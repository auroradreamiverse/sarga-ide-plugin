package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Describes an eligible local, virtual or physical launch destination. */
data class RunDestination(
    val id: String,
    val platform: String,
    val kind: String,
    val version: String,
    val architecture: String,
    val capabilities: CapabilitySet,
)
