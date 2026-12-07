package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies a particular output and the operation that produced it.
 *
 * @property receiptId Receipt identifier issued by the tool, when available.
 * @property nativeOperationId Tool-owned operation identifier associated with the receipt.
 * @property launch The entry and role options for a launchable SDK receipt.
 */
data class ArtefactRef(
    val uri: Uri,
    val format: String,
    val identity: String,
    val target: TargetRef?,
    val producer: String?,
    val source: SourceSpan?,
    val receiptId: String? = null,
    val nativeOperationId: String? = null,
    val launch: LaunchArtefact? = null,
    /** Stage and inputs reported by the SDK for a native build receipt. */
    val buildEvidence: BuildReceiptEvidence? = null,
    /** Persisted identity for an SDK output opened from a Presentation board. */
    val storyboardReceipt: PresentationReceiptRef? = null,
) {
    init {
        require(storyboardReceipt == null ||
            storyboardReceipt.digest == identity && storyboardReceipt.receiptId == receiptId)
    }
}
