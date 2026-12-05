package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies a half-open range and its source revision, when available.
 *
 * @property contentDigest SHA-256 of the saved source bytes used to resolve the range.
 */
data class SourceSpan(
    val uri: Uri,
    val revision: Long?,
    val range: Range,
    val contentDigest: String? = null,
)
