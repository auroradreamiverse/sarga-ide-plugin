package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

class ScaffoldingService(
    private val sdk: SdkProjectAccess,
    gradle: GradleAccess,
) : ScaffoldingPort {
    private val catalogue by lazy(ScaffoldCatalogue::bundled)
    private val validation = ScaffoldValidator(gradle)
    private val planner = ScaffoldPlanner()
    private val writer = ScaffoldWriter(validation)

    override fun projectTypes(): Result<ScaffoldProjectCatalogue> =
        scaffoldResult("scaffold.catalogue") {
            Result.success(catalogue.projectTypes())
        }

    override fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview> =
        scaffoldResult("scaffold.review") { Result.success(ScaffoldProjectReviewer(catalogue).review(selection)) }

    @Synchronized
    override fun createProject(approval: ScaffoldProjectApproval): Result<Uri> =
        scaffoldResult("scaffold.create") {
            val plan = ScaffoldProjectReviewer(catalogue).prepare(approval.selection)
            require(
                plan.review.revision == approval.revision,
            ) { "The project preview changed. Review the files again." }
            Result.success(writer.apply(plan))
        }

    override fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>> =
        sdk.nativeScaffolding.starters(query)

    override fun preview(request: ScaffoldRequest): Result<ScaffoldPlan> = scaffoldResult("scaffold.preview") {
        if (request.selectedStarter != null) {
            validation.nativeRequest(request)
            sdk.nativeScaffolding.preview(request)
        } else {
            val layout = validation.request(request)
            when (val starter = sdk.prepareScaffold(request)) {
                is Result.Success -> Result.success(planner.prepare(request, layout, starter.value))
                is Result.Failure -> starter
            }
        }
    }

    @Synchronized
    override fun create(plan: ScaffoldPlan, grant: ActionGrant): Result<Uri> = scaffoldResult("scaffold.create") {
        require(grant.trusted && grant.action == "project.create" && grant.workspace == plan.workspace &&
            grant.selectionFingerprint == plan.fingerprint && grant.confirmation.isNotBlank()) {
            "Approve this exact scaffold preview to create the project or module."
        }
        if (plan.review == null) {
            Result.success(writer.apply(plan))
        } else {
            sdk.nativeScaffolding.apply(plan, grant)
        }
    }
}
