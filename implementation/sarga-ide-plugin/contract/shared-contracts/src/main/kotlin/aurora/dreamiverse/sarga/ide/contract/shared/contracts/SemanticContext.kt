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
    /** Native diagnostics from discovery of target-visible catalogue exports. */
    val catalogueDiagnostics: List<Diagnostic> = emptyList(),
    /** Canonical SDK result types keyed by the verified public export identity. */
    val catalogueResultTypes: Map<String, String> = emptyMap(),
)
