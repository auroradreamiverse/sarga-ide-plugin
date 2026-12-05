package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeclaredProjectTargets
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.util.UUID

internal class WorkspaceModels {
    private val active = mutableMapOf<Uri, ProjectSnapshot>()
    private val declared = mutableMapOf<Uri, DeclaredEvidence>()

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
    fun publishDeclared(
        previous: WorkspaceRef,
        dialect: SourceDialect,
        discovered: Result<DeclaredProjectTargets>,
        gradleInputsChanged: Boolean = false,
    ): Result<ProjectSnapshot> {
        val current = readCurrent(previous) ?: return stale()
        val published = (discovered as? Result.Success)?.value
        val targets = published?.targets.orEmpty()
        val problems = (discovered as? Result.Failure)?.diagnostics.orEmpty()
        return if (targets.any { it.ref.workspace != previous || it.ref.dialect != dialect }) {
            projectFailure(
                "project.declaration-mismatch",
                "Sarga returned facts for a different workspace or dialect.",
            )
        } else {
            val comparison = previous.copy(revision = 0)
            val snapshot =
                ProjectSnapshot(
                    workspace = comparison,
                    dialect = dialect,
                    targets = targets.bindTo(comparison),
                    active = null,
                    problems = problems.toList(),
                    declaredModules = published?.modules.orEmpty().toMap(),
                )
            val evidence = DeclaredEvidence(published?.fingerprint, snapshot)
            publishDiscovered(current, evidence, forceRevision = gradleInputsChanged && published != null)
        }
    }

    private fun publishDiscovered(
        current: ProjectSnapshot,
        evidence: DeclaredEvidence,
        forceRevision: Boolean,
    ): Result<ProjectSnapshot> {
        val previous = current.workspace
        val previousEvidence = declared[previous.root]
        if (previousEvidence == evidence && !forceRevision) return Result.success(current)

        val workspace = if (previousEvidence == null) previous else previous.copy(revision = previous.revision + 1)
        val rebound = evidence.snapshot.targets.bindTo(workspace)
        val updated =
            evidence.snapshot.copy(workspace = workspace, targets = rebound, active = rebound.retaining(current.active))
        declared[previous.root] = evidence
        active[previous.root] = updated
        return Result.success(updated)
    }

    @Synchronized
    fun publish(previous: WorkspaceRef, model: GradleBuildModel): Result<ProjectSnapshot> {
        val current = readCurrent(previous) ?: return stale()
        val imported = model.project
        if (imported.workspace != previous.copy(revision = previous.revision + 1)) {
            return projectFailure("project.import-mismatch", "Gradle returned a model for a different workspace revision.")
        }

        val declaredTargets = declared[previous.root]?.snapshot?.targets.orEmpty()
        val additional =
            declaredTargets.filter { target ->
                target.ref.dialect == imported.dialect && imported.targets.retaining(target.ref) == null
            }
        val targets = imported.targets + additional.bindTo(imported.workspace)
        val next =
            imported.copy(
                active = targets.retaining(current.active) ?: imported.active,
                targets = targets,
                declaredModules = current.declaredModules,
            )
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
        declared.remove(workspace.root)
        return previous
    }

    private fun readCurrent(workspace: WorkspaceRef): ProjectSnapshot? =
        active[workspace.root]?.takeIf { it.workspace == workspace }

    private fun stale(): Result.Failure =
        projectFailure("project.stale", "Refresh the selection from the current workspace revision.")

    private data class DeclaredEvidence(
        val fingerprint: String?,
        val snapshot: ProjectSnapshot,
    )
}

private fun List<TargetModel>.bindTo(workspace: WorkspaceRef): List<TargetModel> =
    map { it.copy(ref = it.ref.copy(workspace = workspace)) }

private fun List<TargetModel>.retaining(previous: TargetRef?): TargetRef? =
    previous?.let { selected ->
        firstOrNull { it.ref.module == selected.module && it.ref.target == selected.target }?.ref
    }

internal fun projectFailure(code: String, message: String): Result.Failure =
    Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
