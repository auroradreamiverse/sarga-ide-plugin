package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Freezes the intended file changes with context and recorded preconditions.
 *
 * @property review The SDK-owned file and registration manifest, when the SDK applies the plan.
 */
data class ScaffoldPlan(
    val workspace: WorkspaceRef,
    val destination: Uri,
    val fingerprint: String,
    val changes: List<FileChange>,
    val diagnostics: List<Diagnostic>,
    val review: ScaffoldReview? = null,
)
