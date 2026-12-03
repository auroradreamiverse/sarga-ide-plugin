package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries legal symbols, receiver types, expected type and accessible authoring identities. */
data class SemanticContext(
    val source: SourceSnapshot,
    val offset: Int,
    val receiver: String?,
    val expectedType: String?,
    val symbols: List<CompletionItem>,
    val accessibleExports: Set<String>,
    val moduleFingerprints: Map<String, String>,
    /** Whether the SDK has more suggestions for the current editor request. */
    val incomplete: Boolean = false,
    val publishedExports: Map<String, PublishedCompletionExport> = emptyMap(),
)

data class PublishedCompletionExport(
    val moduleId: String,
    val moduleFingerprint: String,
    val signature: String,
    val receiverType: String?,
)
