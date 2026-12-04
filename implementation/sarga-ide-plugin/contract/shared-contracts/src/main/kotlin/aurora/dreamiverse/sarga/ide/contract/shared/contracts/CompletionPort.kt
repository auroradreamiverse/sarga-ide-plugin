package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns legal suggestions and resolvable edits for the active context. */
interface CompletionPort {
    /** Returns the module fingerprints of the verified bundle selected for this dialect. */
    fun catalogueModules(dialect: SourceDialect): Map<String, String>

    fun complete(context: SemanticContext): Result<CompletionResult>
    fun resolve(context: SemanticContext, id: String): Result<CompletionItem>
}
