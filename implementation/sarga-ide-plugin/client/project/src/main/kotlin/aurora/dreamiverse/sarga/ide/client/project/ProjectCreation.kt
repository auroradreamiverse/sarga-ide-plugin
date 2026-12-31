package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectScaffoldingClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

/** Keeps a scaffold request and its reviewed plan bound to the active workspace revision. */
internal class ProjectCreation(
    private val model: ProjectModelPort,
    private val scaffold: ScaffoldingPort,
) : ProjectScaffoldingClientApi {
    override val projectTypes: Result<ScaffoldProjectCatalogue>
        get() = scaffold.projectTypes()

    override fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview> =
        scaffold.reviewProject(selection)

    override fun createProject(approval: ScaffoldProjectApproval): Result<Uri> = scaffold.createProject(approval)

    override fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>> =
        forCreation(query.workspace, query.kind, query.dialect) { scaffold.starters(query) }

    override fun preview(request: ScaffoldRequest): Result<ScaffoldPlan> =
        forCreation(request.workspace, request.kind, request.dialect) { scaffold.preview(request) }

    override fun create(
        plan: ScaffoldPlan,
        grant: ActionGrant,
    ): Result<Uri> {
        val choice = plan.review?.selection
        return forCreation(plan.workspace, choice?.kind, choice?.dialect) { scaffold.create(plan, grant) }
    }

    private inline fun <T> forCreation(
        workspace: WorkspaceRef,
        kind: String?,
        dialect: SourceDialect?,
        action: () -> Result<T>,
    ): Result<T> =
        when (val project = model.current(workspace)) {
            is Result.Failure -> {
                project
            }

            is Result.Success -> {
                val inherited = project.value.dialect
                if ((kind == "module" || kind == "submodule") && dialect != inherited) {
                    Result.failure(
                        listOf(
                            Diagnostic(
                                "project.scaffold-dialect",
                                "error",
                                "Select a starter that uses the current project's ${inherited.id} dialect.",
                                null,
                                null,
                                null,
                            ),
                        ),
                    )
                } else {
                    action()
                }
            }
        }
}
