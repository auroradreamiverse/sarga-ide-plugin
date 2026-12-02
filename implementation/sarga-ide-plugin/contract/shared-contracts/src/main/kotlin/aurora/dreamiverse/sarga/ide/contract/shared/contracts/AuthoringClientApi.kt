package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes source editing, autocomplete and documentation requests to editor adapters. */
interface AuthoringClientApi {
    fun update(source: SourceSnapshot): Result<AnalysisResult>
    fun navigate(query: SourceQuery): Result<Page<SourceMatch>>
    fun edit(query: SourceQuery): Result<EditPlan>
    fun complete(source: SourceSnapshot, offset: Int): Result<CompletionResult>
    fun resolve(source: SourceSnapshot, offset: Int, id: String): Result<CompletionItem>
    fun search(query: DocQuery): Result<Page<DocumentationEntry>>
    fun documentation(query: DocQuery): Result<DocumentationEntry>
    fun example(query: DocQuery, id: String): Result<ExampleRef>
    fun browse(request: DocumentationViewRequest): Operation<DocumentationView>
    fun closeView(view: DocumentationView): Result<Unit>
    fun close(source: SourceSnapshot): Unit
}
