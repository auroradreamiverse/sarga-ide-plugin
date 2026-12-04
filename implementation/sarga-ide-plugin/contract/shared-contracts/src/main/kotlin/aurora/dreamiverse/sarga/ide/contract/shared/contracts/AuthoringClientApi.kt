package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes source editing, navigation and completion requests to editor adapters. */
interface AuthoringClientApi {
    fun update(source: SourceSnapshot): Result<AnalysisResult>
    fun navigate(query: SourceQuery): Result<Page<SourceMatch>>

    /** Discovers edit candidates for the exact document and its current open peers. */
    fun editContext(query: SourceQuery): Result<AnalysisResult>

    fun edit(query: SourceQuery): Result<EditPlan>
    fun complete(source: SourceSnapshot, offset: Int): Result<CompletionResult>
    fun resolve(source: SourceSnapshot, offset: Int, id: String): Result<CompletionItem>
    fun close(source: SourceSnapshot): Unit
}
