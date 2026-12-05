package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.atomic.AtomicBoolean

/** Reads ordered SDK checkpoints and releases an observation independently of the underlying run. */
internal class SdkDebugSession(
    private val selected: SdkRunBinding,
    val initial: DebugSnapshot,
    private val adoptedConfigurationStop: Boolean = false,
) {
    constructor(selected: SdkRunBinding, native: JsonNode) : this(selected, decodeInitial(selected, native))

    private val watching = AtomicBoolean()
    private val sessionId = initial.sessionId
    private val controls = SdkDebugControls(selected)
    private var current = initial
    private var after = 0L

    fun adoptedStopRequests(): SdkIdeRequests? = selected.requests.takeIf { adoptedConfigurationStop }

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
                        val next = accept(event)
                        if (next.mode != "terminated") operation.publish("checkpoint", OperationPhase.RUNNING, next)
                    }
                    if (value.terminal && !operation.isCancelled) {
                        val final = synchronized(this) { current }
                        require(final.mode == "terminated") { "Sarga ended observation without a terminal checkpoint." }
                        finished()
                        outcome = Result.success(final)
                    }
                    if (!value.terminal && value.events.isEmpty()) Thread.sleep(EMPTY_PAGE_DELAY_MS)
                }
            }
        }
        return if (operation.isCancelled) sdkCancelled() else checkNotNull(outcome)
    }

    @Synchronized
    private fun accept(event: JsonNode): DebugSnapshot {
        current = current.applyCheckpoint(event)
        after = event.debugLong("sequence")
        return current
    }

    @Synchronized
    fun command(command: DebugCommand): Result<DebugSnapshot> {
        if (current.mode == "terminated") return sdkFailure("sdk.debug-stale", "Select an active debugger session.")
        return controls.apply(current, command).also { result ->
            if (result is Result.Success) current = result.value
        }
    }

    fun detach(): Result<Unit> {
        val request = DebugCommand(selected.run, "detach", null, null, null, null, sessionId)
        return when (val result = command(request)) {
            is Result.Failure -> result
            is Result.Success -> Result.success(Unit)
        }
    }

    private companion object {
        fun decodeInitial(
            selected: SdkRunBinding,
            native: JsonNode,
        ): DebugSnapshot {
            val sessionId = sdkIdeText(native, "sessionId")
            val capabilities = SdkDebugControls(selected).capabilities(native.required("capabilities"))
            val mode = sdkIdeText(native, "mode")
            require(mode in setOf("observe", "interactive")) { "Sarga did not admit a known debugger mode." }
            val hasControls = capabilities.available.any { it != "detach" && it != "debug.observe" }
            val start =
                DebugSnapshot(
                    run = selected.run,
                    mode = if (hasControls) "running" else mode,
                    revision = 0,
                    capabilities = capabilities,
                    frames = emptyList(),
                    bindings = emptyList(),
                    events = emptyList(),
                    diagnostics = emptyList(),
                    sessionId = sessionId,
                    world = selected.world,
                )
            return native.get("snapshot")?.let(start::applyStop) ?: start
        }

        const val EMPTY_PAGE_DELAY_MS = 125L
    }
}
