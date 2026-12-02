package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads the selected Gradle model and invokes explicitly commissioned tasks. */
interface GradleAccess {
    fun dialect(root: Uri): Result<SourceDialect>
    fun close(workspace: WorkspaceRef)
    fun readModel(workspace: WorkspaceRef, grant: ActionGrant): Operation<GradleBuildModel>
    fun validateTask(request: GradleTaskRequest): Result<Unit>
    fun invoke(request: GradleTaskRequest): Operation<BuildOutput>
}
