package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Correlates native stage results and actual outputs with the selected graph revision.
 *
 * @property stageReceipts Receipts reported by each stage, including inputs reused from earlier native operations.
 * @property receiptLineage The stage, output and durable receipt dependencies reported by Sarga.
 */
data class PipelineRun(
    val graph: PipelineGraph?,
    val pipeline: ArtefactRef,
    val states: Map<String, OperationPhase>,
    val evidence: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
    val stageReceipts: Map<String, List<ArtefactRef>> = emptyMap(),
    val receiptLineage: List<PipelineReceiptLineage> = emptyList(),
)
