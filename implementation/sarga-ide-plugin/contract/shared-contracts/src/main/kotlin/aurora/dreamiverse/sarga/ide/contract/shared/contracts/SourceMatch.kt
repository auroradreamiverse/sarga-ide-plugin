package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Names a declaration, reference, hint or source annotation and its origin. */
data class SourceMatch(
    val label: String,
    val kind: String,
    val source: SourceSpan,
    val detail: String?,
    /** SDK symbol identity tied to the source and graph revision. */
    val symbolId: String? = null,
    /** Compiler-reported declaration extent, when distinct from its name selection. */
    val declaration: SourceSpan? = null,
    /** Compiler-attributed call sites in the caller's document. */
    val invocationRanges: List<SourceSpan> = emptyList(),
    /** SDK-reported parameter labels in declaration order. */
    val parameters: List<String> = emptyList(),
    /** Zero-based parameter position resolved for the current cursor. */
    val activeParameter: Int? = null,
)
