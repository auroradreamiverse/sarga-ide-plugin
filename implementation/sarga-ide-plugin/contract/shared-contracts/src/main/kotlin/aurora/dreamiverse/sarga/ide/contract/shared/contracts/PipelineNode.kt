package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies one stage, its typed slots, output destination and source. */
data class PipelineNode(
    val id: String,
    val label: String,
    val inputTypes: Map<String, String>,
    val outputTypes: Map<String, String>,
    val destination: Uri?,
    val source: SourceSpan?,
)
