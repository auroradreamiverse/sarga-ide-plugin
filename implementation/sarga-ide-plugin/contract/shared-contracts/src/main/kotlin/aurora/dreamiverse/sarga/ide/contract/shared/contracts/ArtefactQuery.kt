package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Filters saved outputs for the exact target.
 *
 * @property operationId The native SDK operation to filter by.
 * @property producerId The native SDK provider to filter by.
 * @property stageId The stage that published the receipt.
 * @property variantId The build variant that produced the output.
 * @property toolchainId The toolchain that produced the output.
 * @property limit The maximum size of the SDK receipt page, when explicitly selected.
 * @property source Source selected for recorded provenance filtering.
 */
data class ArtefactQuery(
    val target: TargetRef,
    val format: String?,
    val producer: String?,
    val cursor: String?,
    val operationId: String? = null,
    val producerId: String? = null,
    val stageId: String? = null,
    val variantId: String? = null,
    val toolchainId: String? = null,
    val limit: Int? = null,
    val source: SourceSpan? = null,
)
