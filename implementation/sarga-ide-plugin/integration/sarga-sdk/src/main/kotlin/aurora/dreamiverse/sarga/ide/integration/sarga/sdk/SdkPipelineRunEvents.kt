package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode

/** Retains stage outputs and reused inputs under their actual native receipt identities. */
internal class SdkPipelineRunEvents(
    private val scope: SdkBuildScope,
    private val pipelineId: String,
    private val graph: PipelineGraph,
    private val nativeId: String,
    private val operation: SdkOperation<PipelineRun>,
) {
    private val states = linkedMapOf<String, OperationPhase>()
    private val receipts = linkedMapOf<String, List<ArtefactRef>>()
    private val diagnostics = linkedSetOf<Diagnostic>()
    private val knownStages = graph.nodes.map { it.id }.toSet()

    fun event(envelope: JsonNode) {
        require(sdkIdeText(envelope, "graphRevision") == graph.revision) {
            "Sarga reported a different graph in a pipeline stage event."
        }
        val value = envelope.required("result")
        require(
            sdkIdeText(value, "stageId") == sdkIdeText(envelope, "stageId") &&
                sdkIdeText(value, "state") == sdkIdeText(envelope, "state"),
        ) {
            "Sarga returned inconsistent pipeline stage attribution."
        }
        val stage = readStage(value)
        operation.publish(stage, states.getValue(stage), snapshot = snapshot())
    }

    fun finish(completion: JsonNode): Result<PipelineRun> {
        val status = sdkIdeText(completion, "status")
        val diagnostics = sdkIdeDiagnostics(completion)
        this.diagnostics.addAll(diagnostics)
        completion.path("result").takeUnless { it.isMissingNode || it.isNull }?.let { result ->
            require(
                sdkIdeText(result, "pipelineRef") == pipelineId &&
                    sdkIdeText(result, "graphRevision") == graph.revision &&
                    sdkIdeText(result, "runId") == nativeId,
            ) { "Sarga completed a different pipeline selection." }
            result.items("stages").forEach(::readStage)
        }
        val snapshot = snapshot()
        val phase =
            when (status) {
                "ok" -> OperationPhase.COMPLETED
                "cancelled" -> OperationPhase.CANCELLED
                else -> OperationPhase.FAILED
            }
        val result =
            if (phase == OperationPhase.COMPLETED) Result.success(snapshot) else Result.failure(diagnostics)
        operation.publish("pipeline", OperationPhase.RUNNING, snapshot = snapshot)
        operation.finishNative(phase, result, snapshot.evidence, diagnostics)
        return result
    }

    private fun readStage(value: JsonNode): String {
        val stage = sdkIdeText(value, "stageId")
        require(stage in knownStages) { "Sarga reported an undisclosed pipeline stage." }
        val phase =
            when (val state = sdkIdeText(value, "state")) {
                "running" -> OperationPhase.RUNNING
                "reused" -> OperationPhase.REUSED
                "completed" -> OperationPhase.COMPLETED
                "failed" -> OperationPhase.FAILED
                "cancelled" -> OperationPhase.CANCELLED
                "unexecuted" -> OperationPhase.SKIPPED
                else -> error("Sarga returned an unknown pipeline stage state: $state.")
            }
        states[stage] = phase
        diagnostics.addAll(sdkIdeDiagnostics(value))
        val current =
            value.items("receipts").map { receipt ->
                val linked = receipt.required("workflow")
                require(
                    sdkIdeText(receipt, "stageId") == stage &&
                        sdkIdeText(linked, "pipelineRef") == pipelineId &&
                        sdkIdeText(linked, "graphRevision") == graph.revision,
                ) {
                    "Sarga returned a receipt for a different pipeline stage or revision."
                }
                val ref =
                    SdkReceiptRecord(
                        receipt,
                        scope,
                        "current",
                    ).summary(checkNotNull(graph.pipeline.target), emptyList()).ref
                require(ref.nativeOperationId == nativeId || phase == OperationPhase.REUSED) {
                    "Sarga returned a produced receipt from another pipeline execution."
                }
                if (ref.nativeOperationId == nativeId) ref.copy(producer = operation.id) else ref
            }
        if (current.isNotEmpty()) receipts[stage] = (receipts[stage].orEmpty() + current).distinct()
        return stage
    }

    private fun snapshot(): PipelineRun =
        PipelineRun(
            graph,
            graph.pipeline,
            states.toMap(),
            receipts.values.flatten().filter { it.nativeOperationId == nativeId },
            diagnostics.toList(),
            receipts.toMap(),
        )
}
