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
        val outputs = receipts.record(event)
        if (summary && reported[stage] == phase) return
        operation.publish(
            stage,
            phase,
            outputs = outputs,
            diagnostics = sdkIdeDiagnostics(event),
            progress = percentage(event.path("progress")),
        )
        reported[stage] = phase
    }

    private fun percentage(record: JsonNode): Int? {
        val total = record.path("total")
        if (total.isMissingNode) return null
        val completed = record.path("completed")
        require(
            total.isIntegralNumber && total.longValue() > 0 && completed.isIntegralNumber &&
                completed.longValue() in 0..total.longValue(),
        ) { "Sarga returned invalid build progress." }
        return (completed.doubleValue() / total.doubleValue() * PERCENT_SCALE).toInt()
    }

    private companion object {
        const val PERCENT_SCALE = 100
    }
}
