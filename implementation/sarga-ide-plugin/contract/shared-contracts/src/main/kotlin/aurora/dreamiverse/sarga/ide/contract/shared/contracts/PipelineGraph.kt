package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Carries the resolved graph revision and its typed nodes and handoffs.
 *
 * @property inputRevision SDK revision of the declared inputs in a resolved graph.
 * @property profile Effective tool profile when the SDK identifies one for the graph.
 * @property exports Declared whole-pipeline exports in SDK order.
 */
data class PipelineGraph(
    val pipeline: ArtefactRef,
    val revision: String,
    val nodes: List<PipelineNode>,
    val handoffs: List<PipelineHandoff>,
    val resolved: Boolean = true,
    val dependencies: Map<String, List<String>> = emptyMap(),
    val diagnostics: List<Diagnostic> = emptyList(),
    val inputRevision: String? = null,
    val profile: String? = null,
    val exports: List<PipelineExport> = emptyList(),
)

/**
 * A declared whole-pipeline output and its SDK producer identity.
 *
 * @property id Declared export name.
 * @property producer Output selected by the export.
 * @property destination Declared destination when provided.
 */
data class PipelineExport(
    val id: String,
    val producer: PipelineProducer,
    val destination: String?,
)
