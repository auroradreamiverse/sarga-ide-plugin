package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes the open, import, target selection and creation interactions. */
interface ProjectClientApi {
    fun open(root: Uri): Result<ProjectSnapshot>
    fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot>
    fun select(target: TargetRef): Result<TargetModel>
    fun current(workspace: WorkspaceRef): Result<ProjectSnapshot>
    fun forSource(workspace: WorkspaceRef, uri: Uri): Result<List<TargetModel>>

    /** Lists starters in the current workspace for the selected creation context. */
    fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>>

    fun preview(request: ScaffoldRequest): Result<ScaffoldPlan>
    fun create(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri>
    fun close(workspace: WorkspaceRef): Unit
}
