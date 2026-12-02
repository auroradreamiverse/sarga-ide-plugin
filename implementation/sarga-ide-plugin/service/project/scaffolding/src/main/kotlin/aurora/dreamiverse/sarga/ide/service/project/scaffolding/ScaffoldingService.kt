package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldingPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

class ScaffoldingService(
    private val sdk: SdkProjectAccess,
    gradle: GradleAccess,
) : ScaffoldingPort {
    private val validation = ScaffoldValidator(gradle)
    private val planner = ScaffoldPlanner()
    private val writer = ScaffoldWriter(validation)

    override fun preview(request: ScaffoldRequest): Result<ScaffoldPlan> = scaffoldResult("scaffold.preview") {
        val layout = validation.request(request)
        when (val starter = sdk.prepareScaffold(request)) {
            is Result.Success -> Result.success(planner.prepare(request, layout, starter.value))
            is Result.Failure -> starter
        }
    }

    @Synchronized
    override fun create(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri> = scaffoldResult("scaffold.create") {
        require(grant.trusted && grant.action == "project.create" && grant.workspace == plan.workspace &&
            grant.selectionFingerprint == plan.fingerprint && grant.confirmation.isNotBlank()) {
            "Approve this exact scaffold preview to create the project or module."
        }
        Result.success(writer.apply(plan))
    }
}
