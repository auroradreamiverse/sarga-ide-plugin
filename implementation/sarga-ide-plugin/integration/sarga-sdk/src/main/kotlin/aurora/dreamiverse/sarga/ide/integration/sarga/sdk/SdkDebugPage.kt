package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCheckpoint
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceEvidence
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
    val events = mutableListOf<JsonNode>()
    var terminal: JsonNode? = null
    val reply =
        requests.stream("debug.observe", mapOf("sessionId" to sessionId, "afterSequence" to after)) { record ->
            require(terminal == null) { "Sarga returned a debugger record after the page response." }
            when (sdkIdeText(record, "type")) {
                "event" -> {
                    require(
                        sdkIdeText(record, "sessionId") == sessionId &&
                            record.long("sequence") == after + events.size + 1,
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
    val cursor = page.long("afterSequence")
    val finished = page.required("terminal")
    require(
        reply.exitCode == 0 && sdkIdeText(page, "sessionId") == sessionId &&
            finished.isBoolean && cursor == after + events.size && page.items("events").isEmpty,
    ) { "Sarga returned an inconsistent debugger page." }
    return Result.success(SdkDebugPage(events, cursor, finished.booleanValue()))
}

internal fun DebugSnapshot.applyCheckpoint(
    event: JsonNode,
    nativeRunId: String?,
): DebugSnapshot {
    require(sdkIdeText(event, "runId") == nativeRunId) { "Sarga returned a checkpoint for a different run." }
    val kind = sdkIdeText(event, "kind")
    require(kind in setOf("checkpoint", "terminated", "detached")) {
        "Sarga reported an interactive stop in an observation session."
    }
    val evidence =
        event
            .get("sourceMap")
            ?.also { require(it.isArray) }
            ?.map { record ->
                DebugSourceEvidence(
                    sdkIdeText(record, "unitId"),
                    sdkIdeText(record, "nativeInputId"),
                    record.path("generatedDigest").textValue(),
                    record.path("firstLine").takeIf(JsonNode::isInt)?.intValue(),
                    record.path("lastLine").takeIf(JsonNode::isInt)?.intValue(),
                    record.path("authored").path("file").textValue(),
                    record
                        .path("authored")
                        .path("line")
                        .takeIf(JsonNode::isInt)
                        ?.intValue(),
                    record
                        .path("authored")
                        .path("column")
                        .takeIf(JsonNode::isInt)
                        ?.intValue(),
                )
            }.orEmpty()
    val checkpoint =
        DebugCheckpoint(
            event.long("sequence"),
            kind,
            sdkIdeText(event, "boundary"),
            event.path("stageId").textValue(),
            event.path("invocationId").textValue(),
            event.path("phase").textValue(),
            evidence,
        )
    return copy(
        mode = if (kind == "checkpoint") "observe" else "terminated",
        checkpoint = checkpoint,
        diagnostics = sdkIdeDiagnostics(event),
        exitCode = event.path("exitCode").takeIf(JsonNode::isInt)?.intValue(),
    )
}

private fun JsonNode.long(field: String): Long =
    required(field).let {
        require(it.isIntegralNumber && it.canConvertToLong()) { "Sarga returned an invalid $field." }
        it.longValue()
    }
