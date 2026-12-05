package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns current suggestions and independent catalogue diagnostics. */
data class CompletionResult(
    val context: SemanticContext,
    val items: List<CompletionItem>,
    val diagnostics: List<Diagnostic>,
)
