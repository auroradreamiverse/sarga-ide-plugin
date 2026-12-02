package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

internal class PipelineProjection {
    fun check(graph: PipelineGraph): Result<PipelineGraph> {
        val nodes = graph.nodes.associateBy { it.id }
        if (graph.revision.isBlank() || nodes.size != graph.nodes.size || nodes.keys.any(String::isBlank)) return invalidGraph()
        if (graph.dependencies.any { (node, parents) -> node !in nodes || parents.any { it == node || it !in nodes } }) {
            return invalidGraph()
        }
        for (edge in graph.handoffs) {
            val from = nodes[edge.fromNode] ?: return invalidGraph()
            val to = nodes[edge.toNode] ?: return invalidGraph()
            if (from.id == to.id || edge.fromSlot.isBlank() || edge.toSlot.isBlank()) return invalidGraph()
            if (graph.resolved && (edge.contract.isNullOrBlank() ||
                    from.outputTypes[edge.fromSlot] != edge.contract || to.inputTypes[edge.toSlot] != edge.contract)) {
                return invalidGraph()
            }
        }
        return Result.success(graph)
    }

    fun apply(previous: PipelineRun, event: OperationEvent<PipelineRun>): Result<PipelineRun> {
        val reported = (event.terminal as? Result.Success)?.value ?: event.snapshot ?: previous
        val graph = reported.graph
        if (reported.pipeline != previous.pipeline || graph?.let { it.pipeline != previous.pipeline } == true ||
            previous.graph?.let { it != graph } == true) {
            return pipelineFailure("pipeline.event-graph", "The pipeline event refers to a different graph revision.")
        }
        if (graph != null) {
            val validation = check(graph)
            if (validation is Result.Failure) return validation
        }
        val nodes = graph?.nodes.orEmpty().map { it.id }.toSet()
        if (reported.states.keys.any { it !in nodes } || (event.stage != "pipeline" && event.stage !in nodes)) {
            return pipelineFailure("pipeline.event-stage", "The pipeline event identifies an unknown stage.")
        }
        val evidence = reported.evidence + event.outputs
        if (evidence.any { it.target != previous.pipeline.target || it.producer != event.operationId || it.identity.isBlank() }) {
            return pipelineFailure("pipeline.event-output", "The pipeline output does not match the selected target and operation.")
        }
        val states = if (event.stage == "pipeline") reported.states else reported.states + (event.stage to event.phase)
        return Result.success(reported.copy(
            states = states,
            evidence = (previous.evidence + evidence).distinct(),
            diagnostics = (previous.diagnostics + reported.diagnostics + event.diagnostics).distinct(),
        ))
    }

    private fun invalidGraph() = pipelineFailure("pipeline.graph-invalid", "The pipeline graph contains invalid stage or slot references.")
}

internal fun pipelineFailure(code: String, message: String): Result.Failure =
    Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
