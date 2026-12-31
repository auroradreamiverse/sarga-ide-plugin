package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Owns the CLI's public IDE session within one SDK connection. */
internal class SdkIdeSession(
    private val channel: SdkConnection,
    private val root: Path,
    private val producer: SdkReceiptProducerSettings? = null,
) {
    private var host: Host? = null
    val editorExports = SdkEditorExports()

    fun <T> editor(
        target: TargetRef,
        operation: String,
        request: (SdkIdeRequests) -> Result<T>,
    ): Result<T> =
        when {
            target.workspace != channel.workspace -> {
                sdkFailure(
                    "sdk.workspace",
                    "Select the active IDE workspace revision.",
                )
            }

            "ide" !in channel.commands -> {
                channel.unsupported(operation)
            }

            else -> {
                exchange(target, projectScoped = true) { requests, _ -> request(requests) }
            }
        }

    fun capabilities(
        target: TargetRef,
        operations: Set<String>,
        requireTarget: Boolean,
    ): Result<CapabilitySet> =
        if (target.workspace != channel.workspace) {
            sdkFailure("sdk.workspace", "Select the active IDE workspace revision.")
        } else {
            exchange(target, projectScoped = true) { requests, graph ->
                if (requireTarget && graph == null) {
                    sdkFailure(
                        "sdk.capability-target",
                        "Select a target from the published Sarga project declarations.",
                    )
                } else {
                    when (val reply = requests.capabilities(operations)) {
                        is Result.Failure -> reply
                        is Result.Success -> Result.success(reply.value.capabilities)
                    }
                }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> exchange(
        target: TargetRef,
        projectScoped: Boolean,
        action: (SdkIdeRequests, String?) -> Result<T>,
    ): Result<T> =
        try {
            val graph = if (projectScoped) declarationsRevision() else null
            val reply = action(targetRequests(target, graph), graph)
            if (projectScoped && graph != declarationsRevision()) {
                sdkFailure("sdk.ide-stale", "The Sarga declarations changed during the IDE request.")
            } else {
                reply
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.ide-request", failure, "The selected Sarga SDK could not answer the IDE request.")
        }

    fun projectRequests(
        target: TargetRef,
        includeTarget: Boolean = true,
    ): SdkIdeRequests {
        require(target.workspace == channel.workspace) { "Select the active IDE workspace revision." }
        val graph = requireNotNull(declarationsRevision()) { "Native operations require sarga.project.json." }
        return if (includeTarget) {
            targetRequests(target, graph)
        } else {
            requests(target.dialect, mapOf("graphRevision" to graph, "moduleId" to target.module))
        }
    }

    fun discoveryRequests(
        target: TargetRef,
        includeTarget: Boolean = true,
    ): SdkIdeRequests {
        require(target.workspace == channel.workspace) { "Select the active IDE workspace revision." }
        val graph = declarationsRevision()
        return if (!includeTarget && graph != null) {
            requests(target.dialect, mapOf("graphRevision" to graph, "moduleId" to target.module))
        } else {
            targetRequests(target, graph)
        }
    }

    fun workspaceRequests(
        dialect: SourceDialect,
        includeGraph: Boolean = true,
    ): SdkIdeRequests {
        val graph = if (includeGraph) declarationsRevision() else null
        return requests(dialect, graph?.let { mapOf("graphRevision" to it) }.orEmpty())
    }

    private fun targetRequests(
        target: TargetRef,
        graph: String?,
    ): SdkIdeRequests =
        requests(
            target.dialect,
            if (graph == null) {
                emptyMap()
            } else {
                mapOf("graphRevision" to graph, "moduleId" to target.module, "targetId" to target.sdkTargetId())
            },
        )

    private fun requests(
        dialect: SourceDialect,
        selection: Map<String, String>,
    ): SdkIdeRequests {
        val current = open()
        val scope =
            mapOf(
                "workspaceUri" to current.workspace.toASCIIString(),
                "sdkRevision" to current.revision,
                "dialect" to dialect.id,
            ) + selection
        return SdkIdeRequests(channel, current.name, current.generation, scope)
    }

    @Synchronized
    private fun open(): Host {
        host?.takeIf { it.process.isAlive }?.let { return it }
        val name = producer?.session ?: "vinyasa-${UUID.randomUUID()}"
        val registry = producer?.let { listOf("--producer-registry", it.registry.toString()) }.orEmpty()
        val child = channel.start(listOf("-C", root.toString(), "ide", "serve", "--session", name) + registry)
        Thread.startVirtualThread { child.errorStream.transferTo(java.io.OutputStream.nullOutputStream()) }
        val ready =
            FutureTask {
                val reader = child.inputStream.bufferedReader(Charsets.UTF_8)
                val first = reader.readLine()
                Thread.startVirtualThread { reader.use { it.transferTo(java.io.Writer.nullWriter()) } }
                first
            }
        Thread.startVirtualThread(ready)
        return try {
            val line =
                checkNotNull(ready.get(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "Sarga ended before announcing the workspace IDE session."
                }
            val record = sdkIdeJson.readTree(line)
            val version = record.path("schemaVersion")
            val workspace = URI(sdkIdeText(record, "workspaceUri"))
            require(
                version.isInt && version.intValue() == SDK_IDE_SCHEMA &&
                    sdkIdeText(record, "session") == name && Path.of(workspace).toRealPath() == root,
            ) { "Sarga announced an incompatible or unrelated workspace IDE session." }
            val generation = sdkIdeText(record, "hostGeneration")
            Host(name, sdkIdeText(record, "sdkRevision"), workspace, generation, child).also { host = it }
        } finally {
            terminateUnannounced(child)
        }
    }

    private fun terminateUnannounced(process: Process) {
        if (host?.process !== process) SdkConnection.terminate(process)
    }

    private fun declarationsRevision(): String? {
        val declarations = root.resolve("sarga.project.json")
        if (Files.notExists(declarations, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(declarations, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "The active Sarga project declarations must be a regular file in the workspace."
        }
        return artefactDigest(declarations)
    }

    private data class Host(
        val name: String,
        val revision: String,
        val workspace: URI,
        val generation: String,
        val process: Process,
    )

    private companion object {
        const val READY_TIMEOUT_SECONDS = 20L
    }
}

internal fun TargetRef.sdkTargetId(): String = if (target.startsWith(':')) target else "${module.trimEnd(':')}:$target"
