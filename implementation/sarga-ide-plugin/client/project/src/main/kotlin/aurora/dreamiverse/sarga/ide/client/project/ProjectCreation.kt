package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectScaffoldingClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

/** Shares local starter previews and application with the editor adapters. */
internal class ProjectCreation(
    private val scaffold: ScaffoldingPort,
) : ProjectScaffoldingClientApi {
    override val projectTypes: Result<ScaffoldProjectCatalogue>
        get() = scaffold.projectTypes()

    override fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview> =
        scaffold.reviewProject(selection)

    override fun createProject(approval: ScaffoldProjectApproval): Result<Uri> = scaffold.createProject(approval)
}
