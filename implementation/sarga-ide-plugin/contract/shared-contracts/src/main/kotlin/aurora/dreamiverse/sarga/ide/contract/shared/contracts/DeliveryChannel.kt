package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Describes a declared release destination and compatible output or prerequisite checks.
 *
 * @property actions Provider action IDs available for selection.
 * @property prerequisites Diagnostics from the declared provider.
 * @property variantId Build variant admitted by this channel when it is restricted.
 * @property requirementsRevision SDK revision of the channel's requirements.
 */
data class DeliveryChannel(
    val id: String,
    val kind: String,
    val label: String,
    val target: TargetRef,
    val capabilities: CapabilitySet,
    val formats: Set<String> = emptySet(),
    val destination: Uri? = null,
    val actions: List<String> = emptyList(),
    val prerequisites: List<Diagnostic> = emptyList(),
    val variantId: String? = null,
    val requirementsRevision: String? = null,
)
