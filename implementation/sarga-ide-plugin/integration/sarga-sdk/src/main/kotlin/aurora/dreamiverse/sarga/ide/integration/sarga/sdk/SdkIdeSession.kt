package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Owns the CLI's public IDE session within one SDK connection. */
internal class SdkIdeSession(
    private val channel: SdkConnection,
) {
    private val root = Path.of(channel.workspace.root).toRealPath()
    private var host: Host? = null

    fun request(
        target: TargetRef,
        operation: String,
        payload: Map<String, Any>,
        projectScoped: Boolean = true,
    ): Result<JsonNode> =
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
                exchange(target, operation, payload, projectScoped)
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private fun exchange(
        target: TargetRef,
        operation: String,
        payload: Map<String, Any>,
        projectScoped: Boolean,
    ): Result<JsonNode> =
        try {
            val current = open()
            val id = UUID.randomUUID().toString()
            val graph = if (projectScoped) declarationsRevision() else null
            val scope =
                mutableMapOf(
                    "workspaceUri" to current.workspace.toASCIIString(),
                    "sdkRevision" to current.revision,
                    "dialect" to target.dialect.id,
                )
            if (graph != null) {
                scope["graphRevision"] = graph
                scope["moduleId"] = target.module
                scope["targetId"] = scopedTargetId(target)
            }
            val request =
                linkedMapOf(
                    "schemaVersion" to SCHEMA_VERSION,
                    "requestId" to id,
                    "operation" to operation,
                    "scope" to scope,
                    "payload" to payload,
                )
            val reply =
                channel.request(
                    listOf("ide", "request", "--session", current.name),
                    json.writeValueAsBytes(request),
                )
            if (projectScoped && graph != declarationsRevision()) {
                sdkFailure("sdk.ide-stale", "The Sarga declarations changed during the IDE request.")
            } else {
                response(reply, id)
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.ide-request", failure, "The selected Sarga SDK could not answer the IDE request.")
        }

    @Synchronized
    private fun open(): Host {
        host?.takeIf { it.process.isAlive }?.let { return it }
        val name = "vinyasa-${UUID.randomUUID()}"
        val child = channel.start(listOf("-C", root.toString(), "ide", "serve", "--session", name))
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
            val record = json.readTree(line)
            val version = record.path("schemaVersion")
            val workspace = URI(requiredText(record, "workspaceUri"))
            require(
                version.isInt && version.intValue() == SCHEMA_VERSION &&
                    requiredText(record, "session") == name && Path.of(workspace).toRealPath() == root,
            ) { "Sarga announced an incompatible or unrelated workspace IDE session." }
            Host(name, requiredText(record, "sdkRevision"), workspace, child).also { host = it }
        } finally {
            terminateUnannounced(child)
        }
    }

    private fun terminateUnannounced(process: Process) {
        if (host?.process !== process) SdkConnection.terminate(process)
    }

    private fun declarationsRevision(): String? {
        val declarations = root.resolve("sarga.project.json")
        if (Files.notExists(declarations)) return null
        require(Files.isRegularFile(declarations, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "The active Sarga project declarations must be a regular file in the workspace."
        }
        return artefactDigest(declarations)
    }

    private fun scopedTargetId(target: TargetRef): String =
        if (target.target.startsWith(':')) target.target else "${target.module.trimEnd(':')}:${target.target}"

    private fun response(
        reply: SdkReply,
        requestId: String,
    ): Result<JsonNode> {
        require(reply.output.isNotBlank()) {
            reply.errors.trim().ifEmpty {
                "The Sarga IDE request exited with code ${reply.exitCode} without a response."
            }
        }
        val envelope = json.readTree(reply.output)
        val version = envelope.path("schemaVersion")
        require(
            version.isInt && version.intValue() == SCHEMA_VERSION && requiredText(envelope, "requestId") == requestId,
        ) {
            "Sarga returned an incompatible or unrelated IDE response."
        }
        return when (requiredText(envelope, "status")) {
            "ok" -> {
                require(reply.exitCode == 0) { "Sarga returned success with a nonzero IDE request exit status." }
                Result.success(envelope.required("result"))
            }

            "rejected", "failed", "cancelled" -> {
                val records = envelope.required("diagnostics")
                require(
                    records.isArray && !records.isEmpty,
                ) { "Sarga returned no diagnostic for the IDE request failure." }
                Result.failure(records.map(::diagnostic))
            }

            else -> {
                sdkFailure("sdk.ide-response", "Sarga returned an unexpected terminal IDE response.")
            }
        }
    }

    private fun diagnostic(node: JsonNode) =
        sdkDiagnostic(requiredText(node, "code"), requiredText(node, "message"))
            .copy(severity = requiredText(node, "severity"))

    private data class Host(
        val name: String,
        val revision: String,
        val workspace: URI,
        val process: Process,
    )

    private companion object {
        const val SCHEMA_VERSION = 1
        const val READY_TIMEOUT_SECONDS = 20L
        val json: ObjectMapper = ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

        fun requiredText(
            node: JsonNode,
            field: String,
        ): String =
            requireNotNull(node.path(field).textValue()?.takeUnless(String::isBlank)) { "Sarga did not return $field." }
    }
}
