package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Provides contextual source analysis, navigation and edit requests. */
interface AnalysisPort {
    fun update(source: SourceSnapshot): Result<AnalysisResult>
    fun symbols(source: SourceSnapshot, offset: Int): Result<SemanticContext>
    fun navigate(query: SourceQuery): Result<Page<SourceMatch>>
    fun edit(query: SourceQuery): Result<EditPlan>
    fun close(source: SourceSnapshot): Unit
}
