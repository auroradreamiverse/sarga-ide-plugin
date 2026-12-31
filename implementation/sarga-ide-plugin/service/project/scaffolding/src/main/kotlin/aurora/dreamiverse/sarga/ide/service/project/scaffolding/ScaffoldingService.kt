package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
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
import java.nio.file.Path

/** Reviews and creates projects from the local IDE catalogue. */
class ScaffoldingService : ScaffoldingPort {
    private val catalogue by lazy(ScaffoldCatalogue::bundled)
    private val validation = ScaffoldValidator()
    private val writer = ScaffoldWriter(validation)

    override fun projectTypes(): Result<ScaffoldProjectCatalogue> =
        scaffoldResult("scaffold.catalogue") {
            Result.success(catalogue.projectTypes())
        }

    override fun reviewProject(selection: ScaffoldProjectSelection): Result<ScaffoldProjectReview> =
        scaffoldResult("scaffold.review") { Result.success(ScaffoldProjectReviewer(catalogue).review(selection)) }

    override fun reviewModule(
        project: ProjectSnapshot,
        selection: ScaffoldModuleSelection,
    ): Result<ScaffoldModulePlan> =
        scaffoldResult("scaffold.module-review") {
            Result.success(ScaffoldModulePlanner(catalogue).prepare(project, selection).review)
        }

    override fun moduleChoices(project: ProjectSnapshot): Result<ScaffoldModuleContext> =
        scaffoldResult("scaffold.module-choices") { Result.success(ScaffoldModuleChoices(catalogue).context(project)) }

    override fun createModule(
        project: ProjectSnapshot,
        approval: ScaffoldModuleApproval,
    ): Result<Uri> =
        scaffoldResult("scaffold.module-create") {
            val planner = ScaffoldModulePlanner(catalogue)

            fun prepared(): LocalModulePlan =
                planner.prepare(project, approval.selection).also {
                    require(it.review.revision == approval.revision) {
                        "The module preview changed. Review the files again."
                    }
                }
            val root = Path.of(project.workspace.root).toRealPath()
            val created = ScaffoldModuleLock(root).use { writer.apply(root, prepared()) { prepared() } }
            Result.success(created)
        }

    @Synchronized
    override fun createProject(approval: ScaffoldProjectApproval): Result<Uri> =
        scaffoldResult("scaffold.create") {
            val plan = ScaffoldProjectReviewer(catalogue).prepare(approval.selection)
            require(
                plan.review.revision == approval.revision,
            ) { "The project preview changed. Review the files again." }
            Result.success(writer.apply(plan))
        }
}
