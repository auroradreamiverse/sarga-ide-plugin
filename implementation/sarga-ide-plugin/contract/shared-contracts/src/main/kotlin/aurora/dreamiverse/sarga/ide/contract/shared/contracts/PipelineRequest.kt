package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects the persisted or authored pipeline, optional stage and declared inputs.
 *
 * @property graphRevision Resolved SDK revision the editor approved for execution.
 * @property inputBindings Saved SDK receipts selected by the exact stage input address.
 * @property authoredPreview Requests read-only inspection of the saved YAML declaration.
 * @property itemReview Original saved subject and measurements when starting from a stage Run review.
 */
data class PipelineRequest(
    val target: TargetRef,
    val pipeline: ArtefactRef,
    val stageId: String?,
    val inputs: List<ArtefactRef>,
    val profile: String?,
    val grant: ActionGrant?,
    val registration: PipelineEntry? = null,
    val graphRevision: String? = null,
    val inputBindings: Map<String, ArtefactRef> = emptyMap(),
    val authoredPreview: Boolean = false,
    val itemReview: BuildItemReview? = null,
)
