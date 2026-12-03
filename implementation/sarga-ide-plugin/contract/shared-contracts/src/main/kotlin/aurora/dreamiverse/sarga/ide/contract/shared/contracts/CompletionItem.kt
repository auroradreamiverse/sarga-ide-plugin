package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Describes a symbol or template and the insertion applicable to the current source. */
data class CompletionItem(
    val id: String,
    val label: String,
    val signature: String?,
    val insertion: String,
    val imports: List<String>,
    val placeholders: List<Range>,
    val doc: String?,
    val edit: SourceEdit?,
    /** Exact auxiliary edits from the SDK, such as imports required by this completion. */
    val additionalEdits: List<SourceEdit> = emptyList(),
)
