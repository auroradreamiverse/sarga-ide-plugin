package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCheckpoint
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import org.eclipse.lsp4j.debug.OutputEventArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient

/** Displays native checkpoint labels and source evidence in the editor's debug console. */
internal object CheckpointOutput {
    fun publish(
        client: IDebugProtocolClient,
        prior: DebugSnapshot?,
        next: DebugSnapshot,
    ) {
        val checkpoint = next.checkpoint
        if (checkpoint != null && checkpoint.sequence > (prior?.checkpoint?.sequence ?: 0L)) {
            client.output(render(checkpoint))
        }
    }

    fun publishAccess(
        client: IDebugProtocolClient,
        snapshot: DebugSnapshot,
    ) {
        val controls = setOf("pause", "resume", "step-in", "step-over", "step-out", "breakpoints.replace")
        val supported = snapshot.capabilities.available - snapshot.capabilities.unavailable.keys
        val interactive = controls.any(supported::contains)
        val mode = if (interactive) "Interactive" else "Observation"
        val reason =
            snapshot.capabilities.unavailable["step-over"]
                ?.message
                ?.takeUnless { interactive }
                ?: "This runtime does not admit interactive stepping.".takeUnless { interactive }
        client.output(
            OutputEventArguments().apply {
                category = "telemetry"
                output = "Sarga debugger access"
                data = mapOf("type" to "sarga.debug.access", "mode" to mode, "reason" to reason.orEmpty())
            },
        )
    }

    private fun render(checkpoint: DebugCheckpoint): OutputEventArguments =
        OutputEventArguments().apply {
            category = "console"
            output =
                buildString {
                    appendLine(
                        listOfNotNull(
                            checkpoint.boundary,
                            checkpoint.phase ?: checkpoint.kind,
                            checkpoint.stage,
                            checkpoint.invocation,
                        ).joinToString(" · "),
                    )
                    checkpoint.sources.forEach { source ->
                        appendLine(
                            listOfNotNull(
                                source.unitId,
                                source.nativeInputId,
                                source.generatedDigest,
                            ).joinToString(" · "),
                        )
                    }
                }
        }
}
