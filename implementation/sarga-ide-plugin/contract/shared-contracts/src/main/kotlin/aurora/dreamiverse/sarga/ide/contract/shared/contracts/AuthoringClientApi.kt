package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes source editing, navigation and completion requests to editor adapters. */
interface AuthoringClientApi {
    fun update(source: SourceSnapshot): Result<AnalysisResult>
    fun navigate(query: SourceQuery): Result<Page<SourceMatch>>
    fun edit(query: SourceQuery): Result<EditPlan>
    fun complete(source: SourceSnapshot, offset: Int): Result<CompletionResult>
    fun resolve(source: SourceSnapshot, offset: Int, id: String): Result<CompletionItem>
    fun close(source: SourceSnapshot): Unit
}
