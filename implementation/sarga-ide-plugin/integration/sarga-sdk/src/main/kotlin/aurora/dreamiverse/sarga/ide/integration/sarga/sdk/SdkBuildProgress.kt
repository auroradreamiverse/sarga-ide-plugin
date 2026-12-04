package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import com.fasterxml.jackson.databind.JsonNode

/** Forwards build updates and fills in final states reported only in the SDK's terminal result. */
internal class SdkBuildProgress(
    private val operation: SdkOperation<BuildOutput>,
    private val receipts: SdkBuildReceipts,
    private val action: String,
) {
    private val reported = mutableMapOf<String, OperationPhase>()

    fun publish(event: JsonNode) = emit(event, summary = false)

    fun reconcile(build: JsonNode) {
        receipts.stages(build).forEach { stage -> emit(stage, summary = true) }
    }

    private fun emit(
        event: JsonNode,
        summary: Boolean,
    ) {
        val stage = event.path("stageId").textValue() ?: action
        val phase =
            when (val state = sdkIdeText(event, "state")) {
                "started" -> OperationPhase.RUNNING
                "completed" -> OperationPhase.COMPLETED
                "reused" -> OperationPhase.REUSED
                "unexecuted", "skipped" -> OperationPhase.SKIPPED
                "failed" -> OperationPhase.FAILED
                "cancelled" -> OperationPhase.CANCELLED
                else -> error("Sarga returned unknown build stage state $state.")
            }
        val previous = reported[stage]
        check(previous == null || previous == OperationPhase.RUNNING || previous == phase) {
            "Sarga changed the final outcome of build stage $stage."
        }
        val diagnostics = sdkIdeDiagnostics(event)
        val progress = percentage(event.path("progress"))
        val outputs = receipts.record(event)
        if (summary && previous == phase) return
        operation.publish(
            stage,
            phase,
            outputs = outputs,
            diagnostics = diagnostics,
            progress = progress,
        )
        reported[stage] = phase
    }

    private fun percentage(record: JsonNode): Int? {
        val total = record.nonnegativeLong("total") ?: return null
        val completed = record.nonnegativeLong("completed")
        require(completed != null && completed <= total) { "Sarga returned invalid build progress." }
        return if (total == 0L) {
            null
        } else {
            (completed.toBigInteger() * PERCENT_SCALE.toBigInteger() / total.toBigInteger()).intValueExact()
        }
    }

    private companion object {
        const val PERCENT_SCALE = 100
    }
}
