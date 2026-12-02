package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns legal suggestions and resolvable edits for the active context. */
interface CompletionPort {
    fun complete(context: SemanticContext): Result<CompletionResult>
    fun resolve(context: SemanticContext, id: String): Result<CompletionItem>
}
