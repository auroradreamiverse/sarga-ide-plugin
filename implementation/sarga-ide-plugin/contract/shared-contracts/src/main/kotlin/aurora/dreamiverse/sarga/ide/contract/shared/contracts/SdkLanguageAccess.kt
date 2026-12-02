package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Provides semantic and documentation results through the selected dialect. */
interface SdkLanguageAccess {
    fun analyse(source: SourceSnapshot): Result<AnalysisResult>
    fun symbols(source: SourceSnapshot, offset: Int): Result<SemanticContext>
    fun navigate(query: SourceQuery): Result<Page<SourceMatch>>
    fun edit(query: SourceQuery): Result<EditPlan>
    fun docs(query: DocQuery): Result<Page<DocumentationEntry>>
    fun browseDocs(request: DocumentationViewRequest): Operation<DocumentationView>
    fun closeDocs(view: DocumentationView): Result<Unit>
}
