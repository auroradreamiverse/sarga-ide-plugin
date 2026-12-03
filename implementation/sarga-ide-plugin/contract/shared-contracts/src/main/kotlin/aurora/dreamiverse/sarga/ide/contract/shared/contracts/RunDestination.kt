package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Describes an eligible local, virtual or physical launch destination.
 *
 * @property launchFormats SDK receipt formats accepted by this destination.
 * @property readiness Signals advertised by the SDK for the destination.
 * @property acceptsArguments Whether the destination admits launch arguments.
 * @property prerequisites Diagnostics to resolve before launching.
 */
data class RunDestination(
    val id: String,
    val platform: String,
    val kind: String,
    val version: String,
    val architecture: String,
    val capabilities: CapabilitySet,
    val launchFormats: List<String> = emptyList(),
    val readiness: List<String> = emptyList(),
    val acceptsArguments: Boolean = false,
    val prerequisites: List<Diagnostic> = emptyList(),
)
