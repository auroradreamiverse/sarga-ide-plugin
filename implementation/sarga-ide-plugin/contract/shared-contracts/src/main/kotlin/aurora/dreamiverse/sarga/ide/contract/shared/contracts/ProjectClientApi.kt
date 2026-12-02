package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes the open, import, target selection and creation interactions. */
interface ProjectClientApi {
    fun open(root: Uri): Result<ProjectSnapshot>
    fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot>
    fun select(target: TargetRef): Result<TargetModel>
    fun preview(request: ScaffoldRequest): Result<ScaffoldPlan>
    fun create(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri>
    fun close(workspace: WorkspaceRef): Unit
}
