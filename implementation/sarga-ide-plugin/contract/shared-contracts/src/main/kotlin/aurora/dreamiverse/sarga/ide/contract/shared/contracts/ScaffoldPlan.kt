package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Freezes the intended local file changes with context and recorded preconditions. */
data class ScaffoldPlan(
    val workspace: WorkspaceRef,
    val destination: Uri,
    val fingerprint: String,
    val changes: List<FileChange>,
    val diagnostics: List<Diagnostic>,
)
