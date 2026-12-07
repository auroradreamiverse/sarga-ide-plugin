package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.gradle.tooling.GradleConnector
import java.nio.file.Path

class GradleConnections(
    sdkHome: Path? = null,
    internal val results: GradleResultMapper = GradleResultMapper(sdkHome?.toString() ?: System.getenv("SARGA_HOME")),
) : AutoCloseable {
    constructor(mapper: GradleResultMapper) : this(null, mapper)

    private val environment = sdkHome?.let { System.getenv() + ("SARGA_HOME" to it.toString()) }
    private val connections = mutableMapOf<WorkspaceRef, GradleConnection>()

    val roots: Set<Uri>
        @Synchronized get() = connections.keys.mapTo(mutableSetOf(), WorkspaceRef::root)

    @Synchronized
    fun acquire(workspace: WorkspaceRef): Result<GradleConnection> {
        return try {
            val root = Path.of(workspace.root).toRealPath()
            Result.success(connections.getOrPut(workspace.copy(revision = 0)) {
                val connection = GradleConnector.newConnector()
                    .forProjectDirectory(root.toFile())
                    .useBuildDistribution()
                    .connect()
                ToolingGradleConnection(connection, root, results, environment)
            })
        } catch (failure: Exception) {
            Result.failure(listOf(gradleDiagnostic("gradle.connection", failure.message ?: failure.javaClass.simpleName)))
        }
    }

    @Synchronized
    internal fun find(workspace: WorkspaceRef): GradleConnection? = connections[workspace.copy(revision = 0)]

    @Synchronized
    fun close(workspace: WorkspaceRef) {
        connections.remove(workspace.copy(revision = 0))?.close()
    }

    @Synchronized
    override fun close() {
        connections.values.forEach(GradleConnection::close)
        connections.clear()
    }
}
