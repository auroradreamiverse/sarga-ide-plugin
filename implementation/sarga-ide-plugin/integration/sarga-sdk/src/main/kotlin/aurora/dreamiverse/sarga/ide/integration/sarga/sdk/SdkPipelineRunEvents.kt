package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineReceiptLineage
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
    private val receiptLineage = linkedMapOf<String, PipelineReceiptLineage>()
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
        val completed = completion.get("result")?.takeUnless(JsonNode::isNull)
        require(
            status != "ok" || completed != null,
        ) { "Sarga ended a successful pipeline without an execution result." }
        completed?.let { result ->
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
        for (receipt in value.items("receipts")) {
            rememberReceipt(stage, phase, receipt)
        }
        return stage
    }

    private fun rememberReceipt(
        stage: String,
        phase: OperationPhase,
        receipt: JsonNode,
    ) {
        val linked = receipt.required("workflow")
        require(
            sdkIdeText(receipt, "stageId") == stage &&
                sdkIdeText(linked, "pipelineRef") == pipelineId &&
                sdkIdeText(linked, "graphRevision") == graph.revision,
        ) { "Sarga returned a receipt for a different pipeline stage or revision." }
        val view = SdkReceiptRecord(receipt, scope, "current").summary(checkNotNull(graph.pipeline.target), emptyList())
        val ref = view.ref
        require(ref.nativeOperationId == nativeId || phase == OperationPhase.REUSED) {
            "Sarga returned a produced receipt from another pipeline execution."
        }
        val output = sdkIdeText(linked, "outputId")
        val published = if (ref.nativeOperationId == nativeId) ref.copy(producer = operation.id) else ref
        val id = checkNotNull(ref.receiptId)
        require(view.dependencyReceiptIds.none { it.isBlank() || it == id }) {
            "Sarga returned an invalid stage receipt dependency."
        }
        val record = PipelineReceiptLineage(stage, output, published, view.dependencyReceiptIds)
        val earlier = receiptLineage.putIfAbsent(id, record)
        require(earlier == null || earlier == record) { "Sarga changed the evidence for an existing stage receipt." }
    }

    private fun snapshot(): PipelineRun {
        val byStage = receiptLineage.values.groupBy({ it.stageId }, { it.receipt })
        return PipelineRun(
            graph,
            graph.pipeline,
            states.toMap(),
            byStage.values.flatten().filter { it.nativeOperationId == nativeId },
            diagnostics.toList(),
            byStage,
            receiptLineage.values.toList(),
        )
    }
}
