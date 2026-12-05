package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries the host authorization for one explicit action and workspace. */
data class ActionGrant(
    val workspace: WorkspaceRef,
    val action: String,
    val trusted: Boolean,
    val selectionFingerprint: String,
    val confirmation: String,
)
