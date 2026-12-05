package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildActionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectModelPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkProjectAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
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
    private val imports = mutableMapOf<WorkspaceRef, ProjectImport>()

    @Synchronized
    override fun open(
        root: Uri,
        gradleInputsChanged: Boolean,
    ): Result<ProjectSnapshot> {
        val directory = try {
            Path.of(root).toRealPath().takeIf(Files::isDirectory)
        } catch (_: Exception) {
            null
        } ?: return projectFailure("project.root", "Choose an existing local project directory.")
        val uri = directory.toUri()
        return when (val dialect = gradle.dialect(uri)) {
            is Result.Failure -> dialect
            is Result.Success -> {
                loadDeclared(uri, dialect.value, gradleInputsChanged)
            }
        }
    }

    private fun loadDeclared(
        root: Uri,
        dialect: SourceDialect,
        gradleInputsChanged: Boolean,
    ): Result<ProjectSnapshot> {
        val current = snapshots.open(root, dialect)
        val discovered = sdk.declaredTargets(current.workspace, dialect)
        val previous =
            if (current.dialect != dialect && discovered is Result.Failure) {
                close(current.workspace)
                snapshots.open(root, dialect).workspace
            } else {
                current.workspace
            }
        val published = snapshots.publishDeclared(previous, dialect, discovered, gradleInputsChanged)
        if (published is Result.Success && published.value.workspace != previous) {
            imports.remove(previous)?.cancel()
        }
        return published
    }

    @Synchronized
    override fun refresh(workspace: WorkspaceRef, grant: ActionGrant): Operation<ProjectSnapshot> {
        if (grant.workspace != workspace || grant.action != "gradle.import" || !grant.trusted || grant.confirmation.isBlank()) {
            return ProjectImport.rejected(projectFailure("project.unapproved", "Approve Gradle import for this workspace."))
        }
        val current = snapshots.read(workspace)
        if (current is Result.Failure) return ProjectImport.rejected(current)
        if (workspace in imports) {
            return ProjectImport.rejected(projectFailure("project.import-active", "A Gradle import is already running for this workspace."))
        }

        val next = workspace.copy(revision = workspace.revision + 1)
        val operation = ProjectImport(
            gradle.readModel(next, grant.copy(workspace = next)),
            accept = { snapshots.publish(workspace, it) },
            finish = { finish(workspace, it) },
        )
        imports[workspace] = operation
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
        imports.keys.filter { it.id == active.id }.forEach { imports.remove(it)?.cancel() }
        gradle.close(active)
        sdk.close(active)
    }

    @Synchronized
    private fun finish(workspace: WorkspaceRef, terminal: Result<ProjectSnapshot>) {
        if (terminal is Result.Failure) snapshots.report(workspace, terminal)
        imports.remove(workspace)
    }
}
