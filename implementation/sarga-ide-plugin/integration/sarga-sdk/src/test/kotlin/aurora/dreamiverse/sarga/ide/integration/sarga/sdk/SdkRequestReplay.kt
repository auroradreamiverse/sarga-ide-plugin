package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** Feeds captured SDK wire records to the real adapter transport without starting a native app. */
internal class SdkRequestReplay(
    root: Path,
    targetId: String,
    generation: String = "recorded-sdk-host",
    commands: Set<String> = setOf("ide"),
) : AutoCloseable {
    private val runner = Files.createDirectory(root.resolve("sdk-replay"))
    private val launcher = runner.resolve("sarga")
    private var next = 0

    val scope: SdkBuildScope
    val target: TargetRef get() = scope.target
    val channel: SdkConnection
    val requests: SdkIdeRequests

    init {
        val project = root.toRealPath()
        val workspace = WorkspaceRef("recorded-course", project.toUri(), 1)
        scope =
            SdkBuildScope(
                project,
                TargetRef(workspace, ":", targetId, launcher.toString(), "recorded-graph", SourceDialect.KOTLIN),
            )
        checkNotNull(javaClass.getResourceAsStream("/sdk-observation-replies/replay-sdk.sh"))
            .use { Files.copy(it, launcher) }
        check(launcher.toFile().setExecutable(true))
        channel = SdkConnection(launcher, workspace, "recorded-sdk", commands, emptySet())
        requests =
            SdkIdeRequests(
                channel,
                "recorded-session",
                generation,
                mapOf(
                    "workspaceUri" to project.toUri().toASCIIString(),
                    "sdkRevision" to "recorded-sdk",
                    "graphRevision" to target.graphFingerprint,
                    "targetId" to target.sdkTargetId(),
                ),
            )
    }

    fun announceSession(generation: String) {
        val record =
            mapOf(
                "schemaVersion" to SDK_IDE_SCHEMA,
                "session" to "sdk-test-session",
                "hostGeneration" to generation,
                "sdkRevision" to "recorded-sdk",
                "workspaceUri" to scope.root.toUri().toASCIIString(),
            )
        Files.writeString(runner.resolve("ready.json"), sdkIdeJson.writeValueAsString(record) + "\n")
    }

    override fun close() = channel.close()

    fun respond(
        operation: String,
        result: JsonNode,
    ) {
        records(
            operation,
            listOf(sdkIdeJson.createObjectNode().put("status", "ok").set<ObjectNode>("result", result)),
            0,
        )
    }

    fun fail(
        operation: String,
        diagnostic: String,
    ) {
        val rejected = sdkIdeJson.createObjectNode().put("status", "rejected")
        rejected
            .putArray(
                "diagnostics",
            ).addObject()
            .put("code", diagnostic)
            .put("message", "The SDK rejected this selection.")
        records(operation, listOf(rejected), 2)
    }

    fun records(
        operation: String,
        replies: List<JsonNode>,
        exit: Int,
    ) {
        val index = next++
        Files.writeString(runner.resolve("operation-$index"), operation)
        Files.writeString(runner.resolve("exit-$index"), exit.toString())
        val wire =
            replies.joinToString(separator = "\n", postfix = "\n") { response ->
                val record =
                    response
                        .deepCopy<ObjectNode>()
                        .put(
                            "schemaVersion",
                            SDK_IDE_SCHEMA,
                        ).put("requestId", "sdk-test-request-id")
                if (!record.has("diagnostics")) record.putArray("diagnostics")
                sdkIdeJson.writeValueAsString(record)
            }
        Files.writeString(runner.resolve("reply-$index.ndjson"), wire)
    }

    fun payload(index: Int): JsonNode =
        sdkIdeJson.readTree(runner.resolve("request-$index.json").toFile()).required("payload")

    fun pauseReply(index: Int): AutoCloseable {
        require(index in 0 until next) { "Queue the recorded reply before pausing it." }
        val gate = Files.createFile(runner.resolve("paused-reply-$index"))
        return AutoCloseable { Files.deleteIfExists(gate) }
    }

    fun awaitRequest(index: Int) {
        val request = runner.resolve("request-$index.json")
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(request) && Files.size(request) > 0) return
            Thread.sleep(10)
        }
        error("The SDK did not receive recorded request $index.")
    }

    fun requestCount(): Long =
        Files.list(runner).use { paths ->
            paths.filter { it.fileName.toString().startsWith("request-") }.count()
        }
}

internal fun sdkObservationFixture(name: String): JsonNode =
    checkNotNull(SdkRequestReplay::class.java.getResourceAsStream("/sdk-observation-replies/$name"))
        .use { sdkIdeJson.readTree(it) }
