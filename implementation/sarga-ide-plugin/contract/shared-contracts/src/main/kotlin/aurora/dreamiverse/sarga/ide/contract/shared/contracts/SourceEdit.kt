package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Replaces a half-open range in one required document revision. */
data class SourceEdit(
    val span: SourceSpan,
    val replacement: String,
)
