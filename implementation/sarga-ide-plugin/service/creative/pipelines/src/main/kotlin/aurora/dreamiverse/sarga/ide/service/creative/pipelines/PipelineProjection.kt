package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

internal class PipelineProjection {
    fun checkCatalogue(
        target: TargetRef,
        result: Result<Page<PipelineEntry>>,
    ): Result<Page<PipelineEntry>> =
        when (result) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val page = result.value
                if (page.revision.isBlank() ||
                    page.items.any {
                        it.revision != page.revision || it.ref?.let { ref -> ref.target != target } == true
                    }
                ) {
                    pipelineFailure(
                        "pipeline.catalogue-scope",
                        "The CLI catalogue does not match the selected project.",
                    )
                } else {
                    result
                }
            }
        }

    fun check(graph: PipelineGraph): Result<PipelineGraph> {
        val nodes = graph.nodes.associateBy { it.id }
        if (graph.revision.isBlank() || nodes.size != graph.nodes.size ||
            nodes.keys.any(String::isBlank)
        ) {
            return invalidGraph()
        }
        if (graph.dependencies.any { (node, parents) ->
                node !in nodes || parents.any { it == node || it !in nodes }
            }
        ) {
            return invalidGraph()
        }
        for (edge in graph.handoffs) {
            val from = nodes[edge.fromNode] ?: return invalidGraph()
            val to = nodes[edge.toNode] ?: return invalidGraph()
            if (from.id == to.id || edge.fromSlot.isBlank() || edge.toSlot.isBlank()) return invalidGraph()
            val output = from.outputTypes[edge.fromSlot]
            val input = to.inputTypes[edge.toSlot]
            val matches = !edge.contract.isNullOrBlank() && output == edge.contract && input == edge.contract
            if (graph.resolved && !matches) return invalidGraph()
        }
        return Result.success(graph)
    }

    fun apply(
        previous: PipelineRun,
        event: OperationEvent<PipelineRun>,
    ): Result<PipelineRun> {
        val reported = (event.terminal as? Result.Success)?.value ?: event.snapshot ?: previous
        val evidence = reported.evidence + event.outputs
        val invalid = validate(previous, reported, event, evidence)
        if (invalid != null) return invalid
        val states = if (event.stage == "pipeline") reported.states else reported.states + (event.stage to event.phase)
        return Result.success(
            reported.copy(
                states = states,
                evidence = (previous.evidence + evidence).distinct(),
                diagnostics = (previous.diagnostics + reported.diagnostics + event.diagnostics).distinct(),
            ),
        )
    }

    private fun validate(
        previous: PipelineRun,
        reported: PipelineRun,
        event: OperationEvent<PipelineRun>,
        evidence: List<ArtefactRef>,
    ): Result.Failure? {
        val pipeline = previous.pipeline
        val graph = reported.graph
        val invalidGraph = verifyGraph(previous, reported)
        val nodes =
            graph
                ?.nodes
                .orEmpty()
                .map { it.id }
                .toSet()
        val invalidStage = event.stage != "pipeline" && event.stage !in nodes
        return when {
            invalidGraph != null -> {
                invalidGraph
            }

            reported.states.keys.any { it !in nodes } || invalidStage -> {
                pipelineFailure("pipeline.event-stage", "The pipeline event identifies an unknown stage.")
            }

            !validStageReceipts(reported, nodes, pipeline.target)
            -> {
                pipelineFailure(
                    "pipeline.event-receipt",
                    "The stage receipt does not match the selected graph and target.",
                )
            }

            evidence.any {
                it.target != pipeline.target || it.producer != event.operationId || it.identity.isBlank()
            } -> {
                pipelineFailure(
                    "pipeline.event-output",
                    "The pipeline output does not match the selected target and operation.",
                )
            }

            else -> {
                null
            }
        }
    }

    private fun verifyGraph(
        previous: PipelineRun,
        reported: PipelineRun,
    ): Result.Failure? {
        val pipeline = previous.pipeline
        val graph = reported.graph
        val changedGraph = previous.graph != null && previous.graph != graph
        val unrelatedGraph = graph != null && graph.pipeline != pipeline
        return if (reported.pipeline != pipeline || changedGraph || unrelatedGraph) {
            pipelineFailure("pipeline.event-graph", "The pipeline event refers to a different graph revision.")
        } else {
            graph?.let(::check) as? Result.Failure
        }
    }

    private fun validStageReceipts(
        run: PipelineRun,
        nodes: Set<String>,
        target: TargetRef?,
    ): Boolean {
        if (run.stageReceipts.keys.any { it !in nodes } ||
            run.stageReceipts.values
                .flatten()
                .any { !validReceipt(it, target) }
        ) {
            return false
        }
        val identities = mutableSetOf<String?>()
        return run.receiptLineage.all { lineage ->
            val id = lineage.receipt.receiptId
            lineage.outputId.isNotBlank() && identities.add(id) &&
                lineage.receipt in run.stageReceipts[lineage.stageId].orEmpty() &&
                lineage.dependencyReceiptIds.none { it.isBlank() || it == id }
        }
    }

    private fun validReceipt(
        receipt: ArtefactRef,
        target: TargetRef?,
    ): Boolean =
        receipt.target == target &&
            listOf(receipt.receiptId, receipt.nativeOperationId, receipt.identity).none { it.isNullOrBlank() }

    private fun invalidGraph() =
        pipelineFailure("pipeline.graph-invalid", "The pipeline graph contains invalid stage or slot references.")
}

internal fun pipelineFailure(
    code: String,
    message: String,
): Result.Failure = Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
