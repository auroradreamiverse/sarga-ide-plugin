package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Provides contextual source analysis, navigation and edit requests. */
interface AnalysisPort {
    fun update(source: SourceSnapshot): Result<AnalysisResult>

    /** Returns legal native symbols and checks any bundled module fingerprints for this target. */
    fun symbols(
        source: SourceSnapshot,
        offset: Int,
        catalogueModules: Map<String, String> = emptyMap(),
    ): Result<SemanticContext>
    fun navigate(query: SourceQuery): Result<Page<SourceMatch>>

    /** Discovers edit candidates for the exact document and its current open peers. */
    fun editContext(query: SourceQuery): Result<AnalysisResult>

    fun edit(query: SourceQuery): Result<EditPlan>
    fun close(source: SourceSnapshot): Unit
}
