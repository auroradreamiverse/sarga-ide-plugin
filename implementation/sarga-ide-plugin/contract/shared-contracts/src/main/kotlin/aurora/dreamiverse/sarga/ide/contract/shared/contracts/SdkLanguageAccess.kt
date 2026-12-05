package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Provides semantic and documentation results through the selected dialect. */
interface SdkLanguageAccess {
    /** Analyses the document and, when peers are supplied, discovers exact edit candidates. */
    fun analyse(
        source: SourceSnapshot,
        editDocuments: List<SourceSnapshot>? = null,
    ): Result<AnalysisResult>

    /** Returns legal native symbols and checks any bundled module fingerprints for this target. */
    fun symbols(
        source: SourceSnapshot,
        offset: Int,
        catalogueModules: Map<String, String> = emptyMap(),
    ): Result<SemanticContext>
    fun navigate(query: SourceQuery): Result<Page<SourceMatch>>
    fun edit(query: SourceQuery): Result<EditPlan>
}
