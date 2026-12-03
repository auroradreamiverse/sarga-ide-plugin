package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCheckpoint
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import org.eclipse.lsp4j.debug.OutputEventArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolClient

/** Displays native checkpoint labels and source evidence in the editor's debug console. */
internal object CheckpointOutput {
    fun publish(
        client: IDebugProtocolClient?,
        prior: DebugSnapshot?,
        next: DebugSnapshot,
    ) {
        val checkpoint = next.checkpoint
        if (checkpoint != null && checkpoint.sequence > (prior?.checkpoint?.sequence ?: 0L)) {
            client?.output(render(checkpoint))
        }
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
