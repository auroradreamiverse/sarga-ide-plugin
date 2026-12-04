package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Groups reviewable edits against exact original snapshots. */
data class EditPlan(
    val target: TargetRef,
    val changes: List<SourceEdit>,
    val diagnostics: List<Diagnostic>,
    /** SDK review revision returned for an edit that requires a second, matching approval. */
    val previewRevision: String? = null,
)
