package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCheckpoint
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode

/** Checks the SDK page envelope and sequence before handing its records to the session. */
internal data class SdkDebugPage(
    val events: List<JsonNode>,
    val afterSequence: Long,
    val terminal: Boolean,
)

internal fun readDebugPage(
    requests: SdkIdeRequests,
    sessionId: String,
    after: Long,
): Result<SdkDebugPage> {
    require(after >= 0) { "Select a nonnegative debugger observation cursor." }
    val events = mutableListOf<JsonNode>()
    var terminal: JsonNode? = null
    val reply =
        requests.stream("debug.observe", mapOf("sessionId" to sessionId, "afterSequence" to after)) { record ->
            require(terminal == null) { "Sarga returned a debugger record after the page response." }
            when (sdkIdeText(record, "type")) {
                "event" -> {
                    val sequence = record.debugLong("sequence")
                    require(
                        sdkIdeText(record, "sessionId") == sessionId && sequence > after &&
                            sequence - after == events.size.toLong() + 1,
                    ) { "Sarga returned an unrelated or out-of-order debugger checkpoint." }
                    events.add(record)
                }

                "terminal" -> {
                    terminal = record
                }

                else -> {
                    error("Sarga returned an unexpected debugger page record.")
                }
            }
        }
    val complete = requireNotNull(terminal) { reply.problem() }
    val status = sdkIdeText(complete, "status")
    if (status != "ok") {
        require(reply.exitCode == sdkIdeFailureExit(status)) { "Sarga returned an inconsistent debugger status." }
        return Result.failure(sdkIdeDiagnostics(complete))
    }
    val page = complete.required("result")
    val cursor = page.debugLong("afterSequence")
    val finished = page.required("terminal")
    require(
        reply.exitCode == 0 && sdkIdeText(page, "sessionId") == sessionId &&
            finished.isBoolean && cursor >= after && cursor - after == events.size.toLong() &&
            page.items("events").isEmpty,
    ) { "Sarga returned an inconsistent debugger page." }
    return Result.success(SdkDebugPage(events, cursor, finished.booleanValue()))
}

internal fun DebugSnapshot.applyCheckpoint(event: JsonNode): DebugSnapshot {
    require(sdkIdeText(event, "runId") == run.nativeRunId) { "Sarga returned a checkpoint for a different run." }
    val process = event.path("processRef").textValue()
    if (run.nativeBinding != null && process != null) {
        require(process == run.processId) { "Sarga returned a debugger event for another native process." }
    }
    val kind = sdkIdeText(event, "kind")
    if (mode == "terminated" && checkpoint?.kind in terminalDebugCheckpoints) return this
    val phase =
        when (kind) {
            "configuration" -> event.get("snapshot")?.takeUnless(JsonNode::isNull)?.let(::applyStop) ?: this
            "stopped" -> applyStop(event.required("snapshot"))
            "continued" -> releaseStop("running")
            "checkpoint" -> this
            "terminated", "detached" -> releaseStop("terminated")
            else -> error("Sarga returned an unknown debugger event kind.")
        }
    val evidence =
        event
            .get(
                "sourceMap",
            )?.also { require(it.isArray) }
            ?.map { sdkSourceEvidence(it, "authored") }
            .orEmpty()
    val checkpoint =
        DebugCheckpoint(
            event.debugLong("sequence"),
            kind,
            sdkIdeText(event, "boundary"),
            event.path("stageId").textValue(),
            event.path("invocationId").textValue(),
            event.path("phase").textValue(),
            evidence,
        )
    val projected = if (mode == "terminated") this else phase
    return projected.copy(
        checkpoint = checkpoint,
        diagnostics = sdkIdeDiagnostics(event),
        exitCode = event.path("exitCode").takeIf(JsonNode::isInt)?.intValue(),
    )
}

private val terminalDebugCheckpoints = setOf("terminated", "detached")

internal fun DebugSnapshot.applyStop(stop: JsonNode): DebugSnapshot {
    val next = stop.debugLong("stopRevision")
    require(next > 0) { "Sarga did not return a valid stopped revision." }
    if (next <= revision) return this
    val threadId = sdkIdeText(stop, "stoppedThreadId")
    val stoppedThread = threads.find { it.id == threadId } ?: DebugThread(threadId, threadId)
    return releaseStop("paused").copy(
        revision = next,
        stopReason = sdkIdeText(stop, "reason"),
        stoppedThreadId = threadId,
        threads = threads.filterNot { it.id == threadId } + stoppedThread,
    )
}

internal fun DebugSnapshot.releaseStop(next: String): DebugSnapshot =
    copy(
        mode = next,
        frames = emptyList(),
        scopes = emptyList(),
        variables = emptyList(),
        evaluation = null,
        stoppedThreadId = null,
        stopReason = null,
        allThreadsStopped = null,
    )

internal fun JsonNode.debugLong(field: String): Long =
    required(field).let {
        require(it.isIntegralNumber && it.canConvertToLong()) { "Sarga returned an invalid $field." }
        it.longValue()
    }
