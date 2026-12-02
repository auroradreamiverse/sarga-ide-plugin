package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Names a declaration, reference, hint or source annotation and its origin. */
data class SourceMatch(
    val label: String,
    val kind: String,
    val source: SourceSpan,
    val detail: String?,
)
