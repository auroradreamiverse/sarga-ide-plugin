package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads the selected Gradle model and invokes explicitly commissioned tasks. */
interface GradleAccess {
    fun readModel(workspace: WorkspaceRef, grant: ActionGrant): Operation<GradleBuildModel>
    fun invoke(request: GradleTaskRequest): Operation<BuildOutput>
}
