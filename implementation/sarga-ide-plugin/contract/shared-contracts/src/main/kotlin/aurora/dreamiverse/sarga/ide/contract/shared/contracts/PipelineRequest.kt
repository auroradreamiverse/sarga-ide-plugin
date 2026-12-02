package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Selects the persisted or authored pipeline, optional stage and declared inputs. */
data class PipelineRequest(
    val target: TargetRef,
    val pipeline: ArtefactRef,
    val stageId: String?,
    val inputs: List<ArtefactRef>,
    val profile: String?,
    val grant: ActionGrant?,
    val registration: PipelineEntry? = null,
)
