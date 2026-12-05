package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes project import and target selection to clients. */
interface ProjectModelPort {
    /** Reads published facts and invalidates prepared state when a watched Gradle input changed. */
    fun open(
        root: Uri,
        gradleInputsChanged: Boolean = false,
    ): Result<ProjectSnapshot>

    fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot>
    fun select(target: TargetRef): Result<TargetModel>
    fun forSource(workspace: WorkspaceRef, uri: Uri): Result<List<TargetModel>>
    fun current(workspace: WorkspaceRef): Result<ProjectSnapshot>
    fun close(workspace: WorkspaceRef): Unit
}
