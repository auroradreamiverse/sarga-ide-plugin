package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode

/** Translates supported editor actions to the public debugger protocol for one native binding. */
internal class SdkDebugControls(
    private val selected: SdkRunBinding,
) {
    private val replies = SdkDebugReplies(selected)

    fun capabilities(native: JsonNode): CapabilitySet {
        val supported = native.strings("controls").toSet()
        val known = actions.filterValues { it in supported }.keys.toMutableSet()
        if (!native.path("configurationStop").booleanValue()) known.remove("configuration-done")
        if (native.path("observation").booleanValue()) known.add("debug.observe")
        val observationOnly = known.all { it == "detach" || it == "debug.observe" }
        val reasons =
            (actions.keys + "debug.observe" - known).associateWith { action ->
                if (observationOnly) {
                    sdkDiagnostic(
                        "sdk.debug-observation-only",
                        "The selected SDK observes run checkpoints. This control is unavailable.",
                    )
                } else {
                    sdkDiagnostic("sdk.debug-control", "The selected native debugger does not expose $action.")
                }
            }
        return CapabilitySet(known, reasons, selected.review.sdkRevision)
    }

    fun apply(
        current: DebugSnapshot,
        command: DebugCommand,
    ): Result<DebugSnapshot> {
        val action = actions[command.action]?.takeIf { command.action in current.capabilities.available }
        val stopped = action in stopActions
        val wrongRevision = command.scopeRevision != null && command.scopeRevision != current.revision
        val missingStop = stopped && (current.stoppedThreadId == null || command.scopeRevision == null)
        return when {
            action == null -> {
                val diagnostic =
                    current.capabilities.unavailable[command.action]
                        ?: sdkDiagnostic(
                            "sdk.debug-control",
                            "The selected native debugger does not expose ${command.action}.",
                        )
                Result.failure(listOf(diagnostic))
            }

            wrongRevision || missingStop -> {
                sdkFailure(
                    "sdk.debug-stale-stop",
                    "Select the latest stopped revision before requesting native debugger data.",
                )
            }

            else -> {
                forward(current, action, stopped, command)
            }
        }
    }

    private fun forward(
        current: DebugSnapshot,
        action: String,
        stopped: Boolean,
        command: DebugCommand,
    ): Result<DebugSnapshot> {
        val revision = current.revision.takeIf { stopped }
        val payload =
            buildMap {
                put("sessionId", current.sessionId)
                put("action", action)
                put("arguments", arguments(action, command))
                revision?.let { put("stopRevision", it) }
            }
        return when (val response = selected.requests.query("debug.control", payload)) {
            is Result.Failure -> {
                response
            }

            is Result.Success -> {
                val reply = response.value
                require(sdkIdeText(reply, "action") == action) { "Sarga acknowledged a different debugger action." }
                requireDebugReference(reply, current.sessionId, revision)
                Result.success(replies.decode(current, command, action, reply))
            }
        }
    }

    private fun arguments(
        action: String,
        command: DebugCommand,
    ): Map<String, Any> =
        when (action) {
            "stack" -> {
                mapOf("threadId" to requireNotNull(command.threadId))
            }

            "scopes" -> {
                mapOf("frameId" to requireNotNull(command.frameId))
            }

            "variables" -> {
                mapOf("reference" to requireNotNull(command.variablesReference))
            }

            "evaluate" -> {
                mapOf(
                    "frameId" to requireNotNull(command.frameId),
                    "expression" to requireNotNull(command.expression),
                    "context" to if (command.action == "evaluate.hover") "hover" else "watch",
                )
            }

            "replaceBreakpoints" -> {
                replacements(requireNotNull(command.breakpointUpdate))
            }

            in motion -> {
                require(command.singleThread != true && command.steppingGranularity == null) {
                    "The selected SDK does not advertise isolated thread control or a stepping granularity."
                }
                command.threadId?.let { mapOf("threadId" to it) }.orEmpty()
            }

            else -> {
                emptyMap()
            }
        }

    private fun replacements(update: BreakpointUpdate): Map<String, Any> {
        val source = SdkEditorDocument.readSaved(selected.scope.root, update.source, update.sourceFingerprint)
        return mapOf(
            "sourceUri" to update.source.toASCIIString(),
            "sourceDigest" to update.sourceFingerprint,
            "breakpoints" to update.breakpoints.mapIndexed { index, spec -> breakpoint(index, spec, source, update) },
        )
    }

    private fun breakpoint(
        index: Int,
        spec: BreakpointSpec,
        source: SdkEditorDocument,
        update: BreakpointUpdate,
    ): Map<String, Any> =
        buildMap {
            require(
                spec.location.uri == update.source &&
                    spec.location.contentDigest in setOf(null, update.sourceFingerprint),
            )
            put("breakpointId", index.toString())
            put("range", source.wireRange(spec.location.range))
            spec.condition?.let { put("condition", it) }
            spec.hitCount?.let { put("hitCount", it.toString()) }
            spec.logMessage?.let { put("logText", it) }
            spec.exception?.let { put("exceptionFilter", it) }
        }

    private companion object {
        private val actions =
            mapOf(
                "threads" to "threads",
                "stack" to "stack",
                "scopes" to "scopes",
                "variables" to "variables",
                "evaluate" to "evaluate",
                "evaluate.hover" to "evaluate",
                "breakpoints.replace" to "replaceBreakpoints",
                "pause" to "pause",
                "resume" to "resume",
                "configuration-done" to "resume",
                "step-in" to "stepIn",
                "step-over" to "stepOver",
                "step-out" to "stepOut",
                "detach" to "detach",
            )
        private val motion = setOf("pause", "resume", "stepIn", "stepOver", "stepOut")
        private val stopActions = (motion - "pause") + setOf("threads", "stack", "scopes", "variables", "evaluate")
    }
}
