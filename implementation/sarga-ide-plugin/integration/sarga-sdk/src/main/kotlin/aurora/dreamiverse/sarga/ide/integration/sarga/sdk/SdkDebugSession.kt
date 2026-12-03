package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.atomic.AtomicBoolean

/** Reads ordered SDK checkpoints and releases an observation independently of the underlying run. */
internal class SdkDebugSession(
    private val selected: SdkRunBinding,
    native: JsonNode,
) {
    private val watching = AtomicBoolean()
    private val sessionId = sdkIdeText(native, "sessionId")
    val initial: DebugSnapshot = initial(native)

    fun observe(
        operation: SdkOperation<DebugSnapshot>,
        finished: () -> Unit,
    ): Result<DebugSnapshot> {
        if (!watching.compareAndSet(false, true)) {
            return sdkFailure("sdk.debug-observing", "The SDK debugger observation is already open.")
        }
        try {
            return readUntilTerminal(operation, finished)
        } finally {
            watching.set(false)
        }
    }

    private fun readUntilTerminal(
        operation: SdkOperation<DebugSnapshot>,
        finished: () -> Unit,
    ): Result<DebugSnapshot> {
        var current = initial
        var after = 0L
        var outcome: Result<DebugSnapshot>? = null
        while (!operation.isCancelled && outcome == null) {
            when (val page = readDebugPage(selected.requests, sessionId, after)) {
                is Result.Failure -> {
                    outcome = page
                }

                is Result.Success -> {
                    val value = page.value
                    for (event in value.events) {
                        if (operation.isCancelled) break
                        current = current.applyCheckpoint(event, selected.run.nativeRunId)
                        if (current.mode !=
                            "terminated"
                        ) {
                            operation.publish("checkpoint", OperationPhase.RUNNING, current)
                        }
                    }
                    if (value.terminal && !operation.isCancelled) {
                        require(
                            current.mode == "terminated",
                        ) { "Sarga ended observation without a terminal checkpoint." }
                        finished()
                        outcome = Result.success(current)
                    }
                    after = value.afterSequence
                    if (!value.terminal && value.events.isEmpty()) Thread.sleep(EMPTY_PAGE_DELAY_MS)
                }
            }
        }
        return if (operation.isCancelled) sdkCancelled() else checkNotNull(outcome)
    }

    fun detach(): Result<Unit> =
        when (
            val result =
                selected.requests.query(
                    "debug.control",
                    mapOf(
                        "sessionId" to sessionId,
                        "action" to "detach",
                        "arguments" to emptyMap<String, String>(),
                    ),
                )
        ) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                require(
                    sdkIdeText(result.value, "sessionId") == sessionId &&
                        sdkIdeText(result.value, "action") == "detach" &&
                        sdkIdeText(result.value, "state") == "detached",
                ) { "Sarga did not acknowledge detaching the exact observation session." }
                Result.success(Unit)
            }
        }

    private fun initial(native: JsonNode): DebugSnapshot {
        val capabilities = native.required("capabilities")
        require(capabilities.path("observation").booleanValue() && sdkIdeText(native, "mode") == "observe") {
            "Sarga did not admit an observation session for the selected run."
        }
        val controls = capabilities.strings("controls").intersect(setOf("detach"))
        val unavailable =
            OBSERVATION_ONLY.associateWith {
                sdkDiagnostic(
                    "sdk.debug-observation-only",
                    "The selected SDK observes run checkpoints. This control is unavailable.",
                )
            }
        return DebugSnapshot(
            run = selected.run,
            mode = "observe",
            revision = 0,
            capabilities = CapabilitySet(controls + "debug.observe", unavailable, selected.review.sdkRevision),
            frames = emptyList(),
            bindings = emptyList(),
            events = emptyList(),
            diagnostics = emptyList(),
            sessionId = sessionId,
            world = selected.world,
        )
    }

    private companion object {
        const val EMPTY_PAGE_DELAY_MS = 125L
        val OBSERVATION_ONLY =
            setOf(
                "pause",
                "continue",
                "step-in",
                "step-over",
                "step-out",
                "evaluate",
                "replace-breakpoints",
                "configuration-done",
            )
    }
}
