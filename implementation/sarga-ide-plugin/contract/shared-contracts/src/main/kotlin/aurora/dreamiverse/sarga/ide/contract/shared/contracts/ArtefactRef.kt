package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies a particular output and the operation that produced it.
 *
 * @property receiptId Receipt identifier issued by the tool, when available.
 * @property nativeOperationId Tool-owned operation identifier associated with the receipt.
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
)
