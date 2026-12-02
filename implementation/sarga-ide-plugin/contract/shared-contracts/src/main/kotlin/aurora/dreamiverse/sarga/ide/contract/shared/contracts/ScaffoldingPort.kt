package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Plans and applies the selected project, module or submodule creation. */
interface ScaffoldingPort {
    fun preview(request: ScaffoldRequest): Result<ScaffoldPlan>
    fun create(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri>
}
