package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Correlates native stage results and actual outputs with the selected graph revision. */
data class PipelineRun(
    val graph: PipelineGraph?,
    val pipeline: ArtefactRef,
    val states: Map<String, OperationPhase>,
    val evidence: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
)
