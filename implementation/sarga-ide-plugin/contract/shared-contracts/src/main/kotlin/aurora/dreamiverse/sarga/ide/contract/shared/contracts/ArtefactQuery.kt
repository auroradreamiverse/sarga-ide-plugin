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
 * @property selection Restricts the result to verified receipts for a sidebar producer.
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
    val selection: ArtefactProducerSelection? = null,
)

/**
 * Additional producer provenance checked against the SDK inventory.
 * @property pipelineRef Exact registered workflow that produced the output.
 * @property graphRevision Recorded graph revision when the selected view has one.
 * @property entryId Entry reported by the launchable receipt.
 * @property sourceSelector Selector whose declaration must match the pinned source range.
 * @property singleSourceDeclaration Whether the language server verified a unique declaration in the source.
 */
data class ArtefactProducerSelection(
    val pipelineRef: String? = null,
    val graphRevision: String? = null,
    val entryId: String? = null,
    val sourceSelector: String? = null,
    val singleSourceDeclaration: Boolean = false,
)
