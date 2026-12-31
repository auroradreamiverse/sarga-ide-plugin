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
    private val selectedStage: String?,
) {
    private val states = linkedMapOf<String, OperationPhase>()
    private val receiptLineage = linkedMapOf<String, PipelineReceiptLineage>()
    private val diagnostics = linkedSetOf<Diagnostic>()
    private val knownStages = graph.nodes.associateBy { it.id }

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
        operation.publish(stage, states.getValue(stage), snapshot = snapshot(), diagnostics = sdkIdeDiagnostics(value))
    }

    fun finish(completion: JsonNode): Result<PipelineRun> {
        val status = sdkIdeText(completion, "status")
        val diagnostics = sdkIdeDiagnostics(completion)
        this.diagnostics.addAll(diagnostics)
        val completed = completion.get("result")?.takeUnless(JsonNode::isNull)
        require(
            status != "ok" || completed != null,
        ) { "Sarga ended a successful pipeline without an execution result." }
        if (completed != null) readCompletion(completed, succeeded = status == "ok")
        val snapshot = snapshot()
        val phase =
            when (status) {
                "ok" -> OperationPhase.COMPLETED
                "cancelled" -> OperationPhase.CANCELLED
                else -> OperationPhase.FAILED
            }
        val result =
            if (phase == OperationPhase.COMPLETED) {
                require(
                    states.values.none {
                        it in unsuccessfulPhases
                    },
                ) { "Sarga reported an unsuccessful stage in a successful pipeline." }
                Result.success(snapshot)
            } else {
                Result.failure(diagnostics.ifEmpty { stageFailureDiagnostics(phase) })
            }
        operation.publish("pipeline", OperationPhase.RUNNING, snapshot = snapshot)
        operation.finishNative(
            phase,
            result,
            snapshot.evidence,
            (result as? Result.Failure)?.diagnostics ?: diagnostics,
        )
        return result
    }

    private fun readCompletion(
        result: JsonNode,
        succeeded: Boolean,
    ) {
        require(
            sdkIdeText(result, "pipelineRef") == pipelineId &&
                sdkIdeText(result, "graphRevision") == graph.revision && sdkIdeText(result, "runId") == nativeId,
        ) { "Sarga completed a different pipeline selection." }
        val rows = result.items("stages")
        val stageIds = rows.map { sdkIdeText(it, "stageId") }.toSet()
        require(stageIds.size == rows.size()) { "Sarga repeated a stage in the final pipeline result." }
        val expected = selectedStage?.let(::setOf) ?: knownStages.keys
        require(!succeeded || stageIds.containsAll(expected)) {
            "Sarga omitted a reviewed stage from the successful pipeline result."
        }
        rows.forEach(::readStage)
        require(!succeeded || selectedStage == null || states[selectedStage] != OperationPhase.SKIPPED) {
            "Sarga skipped the individually reviewed pipeline stage."
        }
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
        recordPhase(stage, phase)
        diagnostics.addAll(sdkIdeDiagnostics(value))
        for (receipt in value.items("receipts")) {
            rememberReceipt(stage, phase, receipt)
        }
        return stage
    }

    private fun stageFailureDiagnostics(phase: OperationPhase): List<Diagnostic> =
        diagnostics
            .ifEmpty {
                if (phase == OperationPhase.CANCELLED) {
                    listOf(sdkDiagnostic(SDK_CANCELLED_CODE, "The Sarga SDK operation was cancelled."))
                } else {
                    listOf(sdkDiagnostic("pipeline.execution", "Sarga ended pipeline execution without a diagnostic."))
                }
            }.toList()

    private fun recordPhase(
        stage: String,
        phase: OperationPhase,
    ) {
        val previous = states[stage]
        require(
            previous == null || previous == phase || previous == OperationPhase.SKIPPED ||
                (previous == OperationPhase.RUNNING && phase != OperationPhase.SKIPPED),
        ) { "Sarga changed an already reported pipeline stage outcome." }
        states[stage] = phase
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
        val declared =
            knownStages
                .getValue(stage)
                .sdkStage
                ?.outputs
                .orEmpty()
                .singleOrNull { it.id == output }
        require(
            declared == null ||
                (ref.format == declared.type && view.metadata["formatVersion"] == declared.version?.toString()),
        ) {
            "Sarga returned a receipt that differs from the declared stage output contract."
        }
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

    private companion object {
        val unsuccessfulPhases = setOf(OperationPhase.RUNNING, OperationPhase.FAILED, OperationPhase.CANCELLED)
    }
}
