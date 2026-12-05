package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.nio.file.Path

class GradleAdapter(
    private val connections: GradleConnections = GradleConnections(),
) : GradleAccess, AutoCloseable {
    override fun dialect(root: Uri): Result<SourceDialect> =
        try {
            Result.success(connections.results.dialect(Path.of(root)))
        } catch (failure: Exception) {
            Result.failure(listOf(gradleDiagnostic("gradle.dialect", failure.message ?: failure.javaClass.simpleName)))
        }

    override fun close(workspace: WorkspaceRef) = connections.close(workspace)

    override fun readModel(workspace: WorkspaceRef, grant: ActionGrant): Operation<GradleBuildModel> =
        withConnection(workspace, grant, "gradle.import", GradleConnection::model)

    override fun taskPaths(target: TargetRef): Result<List<String>> =
        connections.find(target.workspace)?.taskPaths(target)
            ?: Result.failure(listOf(gradleDiagnostic("gradle.not-imported", "Import the selected Gradle workspace.")))

    override fun validateTask(request: GradleTaskRequest): Result<Unit> {
        val grant = request.grant
        if (!grant.trusted || grant.workspace != request.target.workspace || grant.action != request.taskPath ||
            grant.confirmation.isBlank()) {
            return Result.failure(listOf(gradleDiagnostic("gradle.unapproved", "Approve the Gradle action for this workspace.")))
        }
        val connection = connections.find(request.target.workspace)
            ?: return Result.failure(listOf(gradleDiagnostic("gradle.not-imported", "Import the selected Gradle workspace.")))
        return connection.validate(request)
    }

    override fun invoke(request: GradleTaskRequest): Operation<BuildOutput> {
        return withConnection(request.target.workspace, request.grant, request.taskPath) { connection, _ ->
            connection.invoke(request)
        }
    }

    override fun close() = connections.close()

    private fun <T> withConnection(
        workspace: WorkspaceRef,
        grant: ActionGrant,
        action: String,
        operation: (GradleConnection, WorkspaceRef) -> Operation<T>,
    ): Operation<T> {
        if (!grant.trusted || grant.workspace != workspace || grant.action != action || grant.confirmation.isBlank()) {
            return failed(action, listOf(gradleDiagnostic("gradle.unapproved", "Approve the Gradle action for this workspace.")))
        }
        return when (val selected = connections.acquire(workspace)) {
            is Result.Success -> operation(selected.value, workspace)
            is Result.Failure -> failed(action, selected.diagnostics)
        }
    }

    private fun <T> failed(
        action: String,
        diagnostics: List<Diagnostic>,
    ): Operation<T> =
        GradleOperation(action) { _ -> Result.failure(diagnostics) }
}
