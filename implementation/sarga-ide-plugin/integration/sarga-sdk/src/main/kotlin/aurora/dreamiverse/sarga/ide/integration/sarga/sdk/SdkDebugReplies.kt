package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugScope
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionValue
import com.fasterxml.jackson.databind.JsonNode

/** Projects SDK control replies into the matching stop without inventing frames or values. */
internal class SdkDebugReplies(
    selected: SdkRunBinding,
) {
    private val sources = SdkDebugSources(selected)

    fun decode(
        current: DebugSnapshot,
        command: DebugCommand,
        action: String,
        reply: JsonNode,
    ): DebugSnapshot =
        when (action) {
            "threads" -> {
                current.copy(threads = reply.items("threads").map { thread(current, it) })
            }

            "stack" -> {
                val thread = requireNotNull(command.threadId)
                val frames = reply.items("frames").map { frame(current, thread, it) }
                current.copy(frames = current.frames.filterNot { it.threadId == thread } + frames)
            }

            "scopes" -> {
                current.copy(scopes = reply.items("scopes").map { scope(current, command, it) })
            }

            "variables" -> {
                current.copy(variables = reply.items("variables").map(::value))
            }

            "evaluate" -> {
                current.copy(evaluation = value(reply.required("value")))
            }

            "replaceBreakpoints" -> {
                current.copy(bindings = bindings(requireNotNull(command.breakpointUpdate), reply))
            }

            "detach" -> {
                acknowledge(reply, "detached", current.releaseStop("terminated"))
            }

            "pause" -> {
                acknowledge(reply, "pausing", current)
            }

            else -> {
                acknowledge(reply, "continued", current.releaseStop("running"))
            }
        }

    private fun thread(
        current: DebugSnapshot,
        record: JsonNode,
    ): DebugThread {
        requireDebugReference(record, current.sessionId, current.revision)
        return DebugThread(sdkIdeText(record, "threadId"), sdkIdeText(record, "label"))
    }

    private fun frame(
        current: DebugSnapshot,
        thread: String,
        record: JsonNode,
    ): DebugFrame {
        requireDebugReference(record, current.sessionId, current.revision)
        require(sdkIdeText(record, "threadId") == thread) { "Sarga returned a frame from another thread." }
        val source = record.get("source")?.takeUnless(JsonNode::isNull)?.let(sources::resolve)
        return DebugFrame(
            thread,
            sdkIdeText(record, "frameId"),
            sdkIdeText(record, "label"),
            source?.native,
            source?.authored,
            emptyList(),
            source?.mapping,
            source?.evidence,
        )
    }

    private fun scope(
        current: DebugSnapshot,
        command: DebugCommand,
        record: JsonNode,
    ): DebugScope {
        requireDebugReference(record, current.sessionId, current.revision)
        val frame = current.frames.single { it.frameId == command.frameId }
        require(sdkIdeText(record, "frameId") == frame.frameId && sdkIdeText(record, "threadId") == frame.threadId) {
            "Sarga returned a scope from another frame."
        }
        return DebugScope(
            frame.frameId,
            sdkIdeText(record, "label"),
            sdkIdeText(record, "category"),
            sdkIdeText(record, "variableReference"),
        )
    }

    private fun value(record: JsonNode): InspectionValue =
        InspectionValue(
            sdkIdeText(record, "label"),
            sdkIdeText(record, "valueType"),
            display(record.required("value")),
            null,
            record.get("childReference")?.let { sdkIdeText(record, "childReference") },
        )

    private fun display(value: JsonNode): String {
        val tag = value.path(0).textValue()
        val size = if (tag == "null") 1 else 2
        require(tag != null && value.isArray && value.size() == size) {
            "Sarga did not return a typed debugger value."
        }
        val payload = value.path(1)
        return when (tag) {
            "null" -> {
                "null"
            }

            "logical" -> {
                require(payload.isBoolean) { "Sarga returned an invalid logical debugger value." }
                payload.booleanValue().toString()
            }

            "text", "number", "section" -> {
                requireNotNull(payload.textValue()) { "Sarga returned a debugger value with invalid text." }
            }

            "sequence" -> {
                require(payload.isArray) { "Sarga returned an invalid debugger sequence." }
                payload.joinToString(prefix = "[", postfix = "]", transform = ::display)
            }

            "record" -> {
                require(payload.isObject) { "Sarga returned an invalid debugger record." }
                payload.properties().joinToString(prefix = "{", postfix = "}") { (key, field) ->
                    "$key: ${display(field)}"
                }
            }

            "reference" -> {
                require(
                    payload.isArray && payload.all(JsonNode::isTextual),
                ) { "Sarga returned an invalid debugger reference." }
                payload.joinToString(":") { it.textValue() }
            }

            else -> {
                error("Sarga returned an unknown debugger value type.")
            }
        }
    }

    private fun bindings(
        update: BreakpointUpdate,
        reply: JsonNode,
    ): List<BreakpointBinding> {
        val records = reply.items("bindings")
        val byId = records.associateBy { sdkIdeText(it, "breakpointId") }
        val requested = update.breakpoints.indices.mapTo(mutableSetOf(), Int::toString)
        require(byId.keys == requested && byId.size == records.size()) {
            "Sarga returned a different breakpoint selection."
        }
        return update.breakpoints.mapIndexed { index, spec ->
            val record = byId.getValue(index.toString())
            val state = sdkIdeText(record, "state")
            require(
                state in setOf("bound", "pending", "unsupported"),
            ) { "Sarga returned an invalid breakpoint status." }
            val location = record.get("nativeLocation")?.takeUnless(JsonNode::isNull)?.let(sources::resolve)
            val note =
                record.path("reason").textValue()?.let {
                    sdkDiagnostic("sdk.debug-breakpoint", it).copy(severity = "warning")
                }
            BreakpointBinding(
                spec,
                state,
                location?.native,
                note,
                location?.mapping,
                location?.authored,
                location?.evidence,
            )
        }
    }

    private fun acknowledge(
        reply: JsonNode,
        expected: String,
        snapshot: DebugSnapshot,
    ): DebugSnapshot {
        require(sdkIdeText(reply, "state") == expected) { "Sarga did not acknowledge the requested debugger state." }
        return snapshot
    }
}

internal fun requireDebugReference(
    record: JsonNode,
    sessionId: String,
    revision: Long?,
) {
    val returned = record.get("stopRevision")?.let { record.debugLong("stopRevision") }
    require(sdkIdeText(record, "sessionId") == sessionId && returned == revision) {
        "Sarga returned debugger data for a different session or stopped revision."
    }
}
