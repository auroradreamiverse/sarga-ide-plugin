package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Owns one validated Presentation session and the request processes connected to it. */
internal class PresentationHost private constructor(
    private val release: PresentationRelease,
    private val root: Path,
    private val name: String,
    val ref: PresentationSessionRef,
    private val process: Process,
) : AutoCloseable {
    private val requests = ConcurrentHashMap.newKeySet<Process>()
    val isAlive: Boolean get() = process.isAlive

    fun query(
        operation: String,
        payload: Map<String, Any>,
        expectedRevision: String? = null,
        accepted: Boolean = false,
    ): Result<JsonNode> = try {
        exchange(operation, payload, expectedRevision, onEvent = null) { terminal, exit ->
            val expected = if (accepted) "accepted" else "ok"
            if (terminal.requiredText("status") == expected) {
                // Presentation's request command returns 2 for accepted and 0 for completed requests.
                require(exit == if (accepted) 2 else 0)
                Result.success(terminal.required("result"))
            } else {
                require(exit == 2)
                Result.failure(sdkIdeDiagnostics(terminal).also { require(it.isNotEmpty()) })
            }
        }
    } catch (failure: Exception) {
        sdkFailure("PRESENTATION_REQUEST_FAILED", failure)
    }

    fun observe(
        operation: Map<String, Any>,
        onEvent: (JsonNode) -> Unit,
    ): Result<JsonNode> = try {
        exchange("operation.observe", mapOf("operation" to operation), expectedRevision = null, onEvent) { terminal, exit ->
            require(terminal.requiredText("type") == "terminal")
            when (terminal.requiredText("status")) {
                "ok" -> {
                    require(exit == 0)
                    Result.success(terminal)
                }
                "cancelled" -> {
                    require(exit == 2)
                    sdkCancelled()
                }
                else -> {
                    require(exit == 2)
                    Result.failure(sdkIdeDiagnostics(terminal).also { require(it.isNotEmpty()) })
                }
            }
        }
    } catch (failure: Exception) {
        sdkFailure("PRESENTATION_OBSERVATION_FAILED", failure)
    }

    private fun <T> exchange(
        operation: String,
        payload: Map<String, Any>,
        expectedRevision: String?,
        onEvent: ((JsonNode) -> Unit)?,
        result: (JsonNode, Int) -> T,
    ): T {
        val id = UUID.randomUUID().toString()
        val scope = buildMap {
            put("workspaceUri", root.toUri().toASCIIString())
            put("presentationRevision", ref.presentationRevision)
            expectedRevision?.let { put("expectedRevision", it) }
        }
        val input = sdkIdeJson.writeValueAsBytes(mapOf(
            "schemaVersion" to 1, "hostKind" to "presentation", "requestId" to id,
            "operation" to operation, "scope" to scope, "payload" to payload,
        ))
        require(input.size in 1..FRAME_LIMIT) { "The Presentation request exceeds its frame limit." }
        val streamed = onEvent != null
        val args = listOf("ide", "request", "--session", name) + if (streamed) listOf("--events") else emptyList()
        val child = startRequest(args)
        val output = FutureTask {
            child.outputStream.use { it.write(input) }
            child.inputStream.buffered().use { stdout ->
                var frame = response(stdout, id, FRAME_LIMIT)
                while (streamed && frame.requiredText("type") != "terminal") {
                    require(frame.requiredText("type") in setOf("accepted", "event"))
                    checkNotNull(onEvent)(frame)
                    frame = response(stdout, id, FRAME_LIMIT)
                }
                check(stdout.read() == -1) { "Presentation sent records past its terminal response." }
                result(frame, child.waitFor())
            }
        }
        Thread.startVirtualThread(output)
        return try {
            if (streamed) output.get() else output.get(REQUEST_SECONDS, TimeUnit.SECONDS)
        } finally {
            SdkConnection.terminate(child)
            requests.remove(child)
        }
    }

    @Synchronized
    private fun startRequest(args: List<String>): Process {
        check(process.isAlive) { "The selected Presentation host has ended." }
        return launch(release, root, args).also(requests::add)
    }

    @Synchronized
    override fun close() {
        requests.forEach(SdkConnection::terminate)
        requests.clear()
        SdkConnection.terminate(process)
    }

    companion object {
        private const val REQUEST_SECONDS = 20L
        private const val READY_LIMIT = 16 * 1024
        private const val FRAME_LIMIT = 4 * 1024 * 1024

        fun start(workspace: WorkspaceRef, release: PresentationRelease): PresentationHost {
            val root = Path.of(workspace.root).toRealPath()
            val name = "vinyasa-${UUID.randomUUID()}"
            val child = launch(release, root, listOf("-C", root.toString(), "ide", "serve", "--session", name))
            child.outputStream.close()
            val ready = FutureTask { child.inputStream.buffered().use { stream ->
                val record = sdkIdeJson.readTree(readFrame(stream, READY_LIMIT))
                check(record.isObject)
                record
            } }
            Thread.startVirtualThread(ready)
            var admitted = false
            try {
                val record = ready.get(REQUEST_SECONDS, TimeUnit.SECONDS)
                require(record.path("schemaVersion").intValue() == 1 && record.requiredText("hostKind") == "presentation")
                require(record.requiredText("session") == name && URI.create(record.requiredText("workspaceUri")) == root.toUri())
                require(record.requiredText("presentationRevision") == release.selection.version)
                val generation = UUID.fromString(record.requiredText("hostGeneration")).toString()
                val ref = PresentationSessionRef(workspace, release.selection.version, release.selection.manifestDigest, generation)
                return PresentationHost(release, root, name, ref, child).also { admitted = true }
            } finally {
                if (!admitted) SdkConnection.terminate(child)
            }
        }

        private fun launch(release: PresentationRelease, root: Path, arguments: List<String>): Process =
            ProcessBuilder(release.command(arguments))
                .directory(root.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()

        private fun response(stream: InputStream, id: String, limit: Int): JsonNode {
            val record = sdkIdeJson.readTree(readFrame(stream, limit))
            require(record.isObject && record.path("schemaVersion").intValue() == 1)
            require(record.requiredText("hostKind") == "presentation" && record.requiredText("requestId") == id)
            return record
        }

        private fun readFrame(stream: InputStream, limit: Int): ByteArray {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = stream.read()
                if (value == -1 || value == '\n'.code) break
                require(bytes.size() < limit) { "The Presentation response exceeds its frame limit." }
                bytes.write(value)
            }
            check(bytes.size() > 0) { "Presentation ended before sending the expected response." }
            return bytes.toByteArray()
        }
    }
}
