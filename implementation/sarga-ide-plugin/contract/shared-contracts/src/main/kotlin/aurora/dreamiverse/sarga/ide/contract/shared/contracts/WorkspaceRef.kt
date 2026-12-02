package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies one workspace and its imported model revision. */
data class WorkspaceRef(
    val id: String,
    val root: Uri,
    val revision: Long,
)
