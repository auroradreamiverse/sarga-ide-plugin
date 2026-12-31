package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectScaffoldingClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModulePlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

/** Shares local starter previews and application with the editor adapters. */
internal class ProjectCreation(
    private val model: ProjectModelPort,
    private val scaffold: ScaffoldingPort,
) : ProjectScaffoldingClientApi {
    override val projectTypes: Result<ScaffoldProjectCatalogue>
        get() = scaffold.projectTypes()

    override fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview> =
        scaffold.reviewProject(selection)

    override fun createProject(approval: ScaffoldProjectApproval): Result<Uri> = scaffold.createProject(approval)

    override fun moduleChoices(workspace: WorkspaceRef): Result<ScaffoldModuleContext> =
        when (val project = model.current(workspace)) {
            is Result.Success -> scaffold.moduleChoices(project.value)
            is Result.Failure -> project
        }

    override fun reviewModule(selection: ScaffoldModuleSelection): Result<ScaffoldModulePlan> =
        when (val project = model.current(selection.workspace)) {
            is Result.Success -> scaffold.reviewModule(project.value, selection)
            is Result.Failure -> project
        }

    override fun createModule(approval: ScaffoldModuleApproval): Result<Uri> =
        when (val project = model.current(approval.selection.workspace)) {
            is Result.Success -> scaffold.createModule(project.value, approval)
            is Result.Failure -> project
        }
}
