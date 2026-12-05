package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Plans and applies the selected project, module or submodule creation. */
interface ScaffoldingPort {
    /** Lists the starter choices available for the requested project or module. */
    fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>>

    fun preview(request: ScaffoldRequest): Result<ScaffoldPlan>
    fun create(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri>
}
