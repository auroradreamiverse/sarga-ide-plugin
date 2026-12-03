package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Requests a source analysis, navigation or editing action at the selected context. */
data class SourceQuery(
    val source: SourceSnapshot,
    val action: String,
    val offset: Int?,
    val selection: Range?,
    val text: String?,
    val cursor: String?,
    /** Unsaved peer documents in the same selected target and project graph revision. */
    val relatedDocuments: List<SourceSnapshot> = emptyList(),
    val editAction: SourceEditAction? = null,
)
