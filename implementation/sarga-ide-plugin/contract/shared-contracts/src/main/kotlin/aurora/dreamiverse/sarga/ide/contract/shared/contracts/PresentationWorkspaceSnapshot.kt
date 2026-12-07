package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** The independent Presentation installation selected for the workspace. */
data class PresentationInstallationRef(val version: String, val manifestDigest: String, val available: Boolean)

/** Read-only workspace facts shared by the Project and Creative clients. */
data class PresentationWorkspaceSnapshot(
    val workspace: WorkspaceRef,
    val catalogue: Uri?,
    val catalogueDigest: String?,
    val installation: PresentationInstallationRef?,
    val problems: List<Diagnostic>,
)
