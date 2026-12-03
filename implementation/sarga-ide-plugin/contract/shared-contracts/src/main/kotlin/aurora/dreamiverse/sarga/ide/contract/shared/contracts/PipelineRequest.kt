package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Selects the persisted or authored pipeline, optional stage and declared inputs.
 *
 * @property graphRevision Resolved SDK revision the editor approved for execution.
 * @property inputBindings Saved SDK receipts selected by the exact stage input address.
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
)
