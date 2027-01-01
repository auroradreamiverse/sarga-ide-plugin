package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchy
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PreparedProjectTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectScaffoldingClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

/** Resolves project facts and delegates creation to the shared scaffolding client. */
class ProjectClient(
    private val model: ProjectModelPort,
    scaffold: ScaffoldingPort,
) : ProjectClientApi,
    ProjectScaffoldingClientApi by ProjectCreation(model, scaffold) {
    private val preparation = ProjectPreparation(model)

    override fun openPresentation(root: Uri) = model.openPresentation(root)

    override fun open(
        root: Uri,
        gradleInputsChanged: Boolean,
        discoverTargets: Boolean,
    ): Result<ProjectSnapshot> = model.open(root, gradleInputsChanged, discoverTargets)

    override fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot> =
        model.refresh(workspace, grant)

    override fun prepare(
        target: TargetRef,
        grant: ActionGrant,
    ): Operation<PreparedProjectTarget> = preparation.prepare(target, grant)

    override fun select(target: TargetRef): Result<TargetModel> = model.select(target)

    override fun buildHierarchy(workspace: WorkspaceRef): Result<BuildHierarchy> = model.buildHierarchy(workspace)

    override val buildItemReview get() = model.buildItemReview

    override fun buildItemSource(query: BuildItemSourceQuery): Result<SourceSpan> = model.buildItemSource(query)

    override fun measurements(query: BuildMeasurementQuery): Result<BuildMeasurementSet> = model.measurements(query)

    override fun current(workspace: WorkspaceRef): Result<ProjectSnapshot> = model.current(workspace)

    override fun forSource(workspace: WorkspaceRef, uri: Uri): Result<List<TargetModel>> = model.forSource(workspace, uri)

    override fun close(workspace: WorkspaceRef) = model.close(workspace)
}
