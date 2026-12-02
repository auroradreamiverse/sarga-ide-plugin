package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Describes a declared release destination and compatible output or prerequisite checks. */
data class DeliveryChannel(
    val id: String,
    val kind: String,
    val label: String,
    val target: TargetRef,
    val capabilities: CapabilitySet,
    val formats: Set<String> = emptySet(),
    val destination: Uri? = null,
)
