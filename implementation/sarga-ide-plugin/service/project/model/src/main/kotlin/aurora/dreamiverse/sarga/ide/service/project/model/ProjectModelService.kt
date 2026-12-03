package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildActionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.nio.file.Files
import java.nio.file.Path

class ProjectModelService(
    private val gradle: GradleAccess,
    private val sdk: SdkProjectAccess,
    builds: BuildActionAccess,
) : ProjectModelPort {
    private val snapshots = WorkspaceModels()
    private val resolver = TargetResolver(sdk, builds)
    private val imports = mutableMapOf<String, ProjectImport>()

    @Synchronized
    override fun open(root: Uri): Result<ProjectSnapshot> {
        val directory = try {
            Path.of(root).toRealPath().takeIf(Files::isDirectory)
        } catch (_: Exception) {
            null
        } ?: return projectFailure("project.root", "Choose an existing local project directory.")
        val uri = directory.toUri()
        return when (val dialect = gradle.dialect(uri)) {
            is Result.Failure -> dialect
            is Result.Success -> {
                val previous = snapshots.find(uri)
                if (previous != null && previous.dialect != dialect.value) close(previous.workspace)
                Result.success(snapshots.open(uri, dialect.value))
            }
        }
    }

    @Synchronized
    override fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot> {
        if (grant.workspace != workspace || grant.action != "gradle.import" || !grant.trusted || grant.confirmation.isBlank()) {
            return ProjectImport.rejected(projectFailure("project.unapproved", "Approve Gradle import for this workspace."))
        }
        val current = snapshots.read(workspace)
        if (current is Result.Failure) return ProjectImport.rejected(current)
        if (workspace.id in imports) {
            return ProjectImport.rejected(projectFailure("project.import-active", "A Gradle import is already running for this workspace."))
        }

        val next = workspace.copy(revision = workspace.revision + 1)
        val operation = ProjectImport(
            gradle.readModel(next, grant.copy(workspace = next)),
            accept = { snapshots.publish(workspace, it) },
            finish = { finish(workspace, it) },
        )
        imports[workspace.id] = operation
        operation.start()
        return operation
    }

    override fun select(target: TargetRef): Result<TargetModel> = when (val current = snapshots.read(target.workspace)) {
        is Result.Failure -> current
        is Result.Success -> when (val resolved = resolver.resolve(current.value, target)) {
            is Result.Failure -> resolved
            is Result.Success -> snapshots.select(resolved.value)
        }
    }

    override fun forSource(workspace: WorkspaceRef, uri: Uri): Result<List<TargetModel>> =
        when (val current = snapshots.read(workspace)) {
            is Result.Failure -> current
            is Result.Success -> resolver.forSource(current.value, uri)
        }

    override fun current(workspace: WorkspaceRef): Result<ProjectSnapshot> = snapshots.read(workspace)

    @Synchronized
    override fun close(workspace: WorkspaceRef) {
        val active = snapshots.discard(workspace) ?: return
        imports.remove(workspace.id)?.cancel()
        gradle.close(active)
        sdk.close(active)
    }

    @Synchronized
    private fun finish(workspace: WorkspaceRef, terminal: Result<ProjectSnapshot>) {
        if (terminal is Result.Failure) snapshots.report(workspace, terminal)
        imports.remove(workspace.id)
    }
}
