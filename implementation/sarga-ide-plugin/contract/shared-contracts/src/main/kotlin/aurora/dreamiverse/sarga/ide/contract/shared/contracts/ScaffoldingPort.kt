package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Plans and applies the selected project, module or submodule creation. */
interface ScaffoldingPort {
    /** Reads the plugin-owned catalogue without opening an SDK or project. */
    fun projectTypes(): Result<ScaffoldProjectCatalogue>

    /** Reviews the exact local file and registration inventory for new project inputs. */
    fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview>

    /** Creates the project described by the exact reviewed inputs. */
    fun createProject(approval: ScaffoldProjectApproval): Result<Uri>

    /** Lists the starter choices available for the requested project or module. */
    fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>>

    fun preview(request: ScaffoldRequest): Result<ScaffoldPlan>
    fun create(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri>
}
