package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Project creation operations shared by the editor adapters. */
interface ProjectScaffoldingClientApi {
    /** Reads the plugin-owned catalogue without opening an SDK or project. */
    val projectTypes: Result<ScaffoldProjectCatalogue>

    /** Reviews a local project selection against the exact packaged layout. */
    fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview>

    /** Creates the project described by the exact reviewed inputs. */
    fun createProject(approval: ScaffoldProjectApproval): Result<Uri>

    /** Resolves module choices from the selected project and its existing declarations. */
    fun moduleChoices(workspace: WorkspaceRef): Result<ScaffoldModuleContext>

    /** Resolves exact module files without writing to the workspace. */
    fun reviewModule(selection: ScaffoldModuleSelection): Result<ScaffoldModulePlan>

    /** Applies the exact approved module preview under the selected project. */
    fun createModule(approval: ScaffoldModuleApproval): Result<Uri>
}
