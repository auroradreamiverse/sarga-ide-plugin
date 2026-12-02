package aurora.dreamiverse.sarga.ide.client.project

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

/** Keeps a scaffold request and its reviewed plan bound to the active workspace revision. */
internal class ProjectCreation(private val model: ProjectModelPort, private val scaffold: ScaffoldingPort) {
    fun preview(request: ScaffoldRequest): Result<ScaffoldPlan> = when (val project = model.current(request.workspace)) {
        is Result.Failure -> project
        is Result.Success -> scaffold.preview(request)
    }

    fun apply(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri> = when (val project = model.current(plan.workspace)) {
        is Result.Failure -> project
        is Result.Success -> scaffold.create(plan, grant)
    }
}
