package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Links a published source or a saved result to the pipeline named by its provider.
 *
 * @property pipelineId Canonical CLI pipeline selector.
 * @property target Target under which the relationship was observed.
 * @property relation How the pipeline and source are related.
 * @property graphRevision Recorded SDK graph revision when the link comes from a receipt.
 * @property stageId Exact producer stage when present on the receipt.
 * @property receipt Retained output supporting a recorded producer link.
 */
data class SourcePipelineUse(
    val pipelineId: String,
    val target: TargetRef,
    val relation: PipelineSourceRelation,
    val graphRevision: String? = null,
    val stageId: String? = null,
    val receipt: ArtefactRef? = null,
)

/** The published declaration or receipt evidence behind a source link. */
enum class PipelineSourceRelation {
    DEFINITION,
    CONSUMER,
    PRODUCER,
}
