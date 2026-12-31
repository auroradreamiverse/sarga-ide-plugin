package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Plans and applies the selected project, module or submodule creation. */
interface ScaffoldingPort {
    /** Reads the plugin-owned catalogue without opening an SDK or project. */
    fun projectTypes(): Result<ScaffoldProjectCatalogue>

    /** Reviews the exact local file and registration inventory for new project inputs. */
    fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview>

    /** Creates the project described by the exact reviewed inputs. */
    fun createProject(approval: ScaffoldProjectApproval): Result<Uri>

    /** Resolves module choices from the selected project and its existing declarations. */
    fun moduleChoices(project: ProjectSnapshot): Result<ScaffoldModuleContext>

    /** Resolves exact module files without writing to the workspace. */
    fun reviewModule(
        project: ProjectSnapshot,
        selection: ScaffoldModuleSelection,
    ): Result<ScaffoldModulePlan>

    /** Applies the exact approved module preview under the declared project. */
    fun createModule(
        project: ProjectSnapshot,
        approval: ScaffoldModuleApproval,
    ): Result<Uri>
}
