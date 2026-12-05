package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.util.UUID

internal class WorkspaceModels {
    private val active = mutableMapOf<Uri, ProjectSnapshot>()

    @Synchronized
    fun open(root: Uri, dialect: SourceDialect): ProjectSnapshot =
        active.getOrPut(root) {
            val workspace = WorkspaceRef(UUID.randomUUID().toString(), root, 0)
            ProjectSnapshot(workspace, dialect, emptyList(), null, emptyList())
        }

    @Synchronized
    fun find(root: Uri): ProjectSnapshot? = active[root]

    @Synchronized
    fun read(workspace: WorkspaceRef): Result<ProjectSnapshot> =
        readCurrent(workspace)?.let { Result.success(it) } ?: stale()

    @Synchronized
    fun publish(previous: WorkspaceRef, model: GradleBuildModel): Result<ProjectSnapshot> {
        val current = readCurrent(previous) ?: return stale()
        val imported = model.project
        if (imported.workspace != previous.copy(revision = previous.revision + 1)) {
            return projectFailure("project.import-mismatch", "Gradle returned a model for a different workspace revision.")
        }

        val retained = current.active?.let { selected ->
            imported.targets.firstOrNull { it.ref.module == selected.module && it.ref.target == selected.target }?.ref
        }
        val next = imported.copy(active = retained ?: imported.active, targets = imported.targets.toList())
        active[previous.root] = next
        return Result.success(next)
    }

    @Synchronized
    fun select(target: TargetModel): Result<TargetModel> {
        val current = readCurrent(target.ref.workspace) ?: return stale()
        val updated = current.targets.map { if (it.ref == target.ref) target else it }
        active[current.workspace.root] = current.copy(targets = updated, active = target.ref)
        return Result.success(target)
    }

    @Synchronized
    fun report(workspace: WorkspaceRef, failure: Result.Failure) {
        val current = readCurrent(workspace) ?: return
        val previous = current.problems.filterNot { it.code == "project.refresh-failed" }
        val reason = failure.diagnostics.joinToString("\n", transform = Diagnostic::message)
        val problem = Diagnostic(
            "project.refresh-failed", "error", "Showing project revision ${workspace.revision}. $reason", null, null, null,
        )
        active[workspace.root] = current.copy(problems = previous + problem)
    }

    @Synchronized
    fun discard(workspace: WorkspaceRef): WorkspaceRef? {
        val previous = active[workspace.root]?.workspace?.takeIf { it.id == workspace.id } ?: return null
        active.remove(workspace.root)
        return previous
    }

    private fun readCurrent(workspace: WorkspaceRef): ProjectSnapshot? =
        active[workspace.root]?.takeIf { it.workspace == workspace }

    private fun stale(): Result.Failure =
        projectFailure("project.stale", "Refresh the selection from the current workspace revision.")
}

internal fun projectFailure(code: String, message: String): Result.Failure =
    Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
