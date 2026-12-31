package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Project creation operations shared by the editor adapters. */
interface ProjectScaffoldingClientApi {
    /** Reads the plugin-owned catalogue without opening an SDK or project. */
    val projectTypes: Result<ScaffoldProjectCatalogue>

    /** Reviews a local project selection against the exact packaged layout. */
    fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview>

    /** Creates the project described by the exact reviewed inputs. */
    fun createProject(approval: ScaffoldProjectApproval): Result<Uri>

    /** Lists starters in the current workspace for the selected creation context. */
    fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>>

    /** Prepares an exact set of file changes for review. */
    fun preview(request: ScaffoldRequest): Result<ScaffoldPlan>

    /** Applies a reviewed plan after checking its approval and file preconditions. */
    fun create(
        plan: ScaffoldPlan,
        grant: ActionGrant,
    ): Result<Uri>
}
