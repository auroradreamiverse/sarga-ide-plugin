package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries display text, signature, structured docs and available example references. */
data class DocumentationEntry(
    val id: String,
    val title: String,
    val signature: String?,
    val content: String,
    val source: SourceSpan?,
    val examples: List<ExampleRef>,
)
