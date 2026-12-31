package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PreparedProjectTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

class ProjectClient(private val model: ProjectModelPort, scaffold: ScaffoldingPort) : ProjectClientApi {
    private val creation = ProjectCreation(model, scaffold)
    private val preparation = ProjectPreparation(model)

    override fun openPresentation(root: Uri) = model.openPresentation(root)

    override fun open(
        root: Uri,
        gradleInputsChanged: Boolean,
    ): Result<ProjectSnapshot> = model.open(root, gradleInputsChanged)

    override fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot> =
        model.refresh(workspace, grant)

    override fun prepare(
        target: TargetRef,
        grant: ActionGrant,
    ): Operation<PreparedProjectTarget> = preparation.prepare(target, grant)

    override fun select(target: TargetRef): Result<TargetModel> = model.select(target)

    override fun current(workspace: WorkspaceRef): Result<ProjectSnapshot> = model.current(workspace)

    override fun forSource(workspace: WorkspaceRef, uri: Uri): Result<List<TargetModel>> = model.forSource(workspace, uri)

    override val projectTypes: Result<ScaffoldProjectCatalogue>
        get() = creation.projectTypes()

    override fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>> = creation.starters(query)

    override fun preview(request: ScaffoldRequest): Result<ScaffoldPlan> = creation.preview(request)

    override fun create(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri> = creation.apply(plan, grant)

    override fun close(workspace: WorkspaceRef) = model.close(workspace)
}
