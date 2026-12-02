package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies a half-open range in an authored or generated document. */
data class SourceSpan(
    val uri: Uri,
    val revision: Long?,
    val range: Range,
)
