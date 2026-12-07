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
    /** SDK-issued identifiers and editor input for the selected edit action. */
    val actionSelection: EditorActionSelection? = null,
    /** Compiler-issued symbol for expanding a previously resolved hierarchy item. */
    val symbolId: String? = null,
    /** SHA-256 of a saved primary input for a workspace symbol search without an open editor. */
    val savedSourceDigest: String? = null,
)
