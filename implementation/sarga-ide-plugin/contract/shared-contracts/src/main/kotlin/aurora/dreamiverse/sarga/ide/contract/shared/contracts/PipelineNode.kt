package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Identifies one stage, its typed slots and parameters, output destination and source.
 *
 * @property parameterTypes Known types of the stage's authored parameter bindings.
 */
data class PipelineNode(
    val id: String,
    val label: String,
    val inputTypes: Map<String, String>,
    val outputTypes: Map<String, String>,
    val destination: Uri?,
    val source: SourceSpan?,
    val parameterTypes: Map<String, String> = emptyMap(),
)
