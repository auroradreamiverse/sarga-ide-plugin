package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Carries the resolved graph revision and its typed nodes and handoffs. */
data class PipelineGraph(
    val pipeline: ArtefactRef,
    val revision: String,
    val nodes: List<PipelineNode>,
    val handoffs: List<PipelineHandoff>,
)
