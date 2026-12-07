package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Queries SDK production choices for one exact board and optional entry.
 *
 * @property board Reviewed board identity and revision.
 * @property shotId Selected entry when requesting shot production.
 */
data class StoryboardActionQuery(
    val board: ArtefactRef,
    val shotId: String? = null,
)

/**
 * The SDK admission choice displayed for review.
 *
 * @property id Declared action ID.
 * @property revision SDK digest of the board and production graph selection.
 * @property boardRevision Board revision bound to the action.
 * @property shotId The action's explicit shot, if selected.
 * @property profile Tool profile used by this action.
 * @property producingTarget SDK pipeline or target identity.
 * @property prerequisites Diagnostics the SDK reported for this choice.
 * @property review Exact SDK authorization plan and authored entry selection when provided.
 */
data class StoryboardAction(
    val id: String,
    val revision: String,
    val boardRevision: String,
    val shotId: String?,
    val profile: String,
    val producingTarget: String,
    val prerequisites: List<Diagnostic>,
    val review: StoryboardActionReview? = null,
)

/**
 * Pins the selections returned by the SDK before storyboard production.
 *
 * @property planId SDK-issued production plan identifier.
 * @property planRevision Revision of the exact reviewed production inputs.
 * @property shotIds Selected native storyboard shots.
 * @property entryIds Selected authored storyboard entries.
 * @property sequenceId Native sequence selected for the authored entry, when present.
 */
data class StoryboardActionReview(
    val planId: String,
    val planRevision: String,
    val shotIds: List<String>,
    val entryIds: List<String>,
    val sequenceId: String? = null,
)

/**
 * Submits only the SDK action the user reviewed.
 *
 * @property board Exact board identity and revision.
 * @property action Approved action and profile.
 * @property grant Authorization for the requested production.
 */
data class StoryboardProductionRequest(
    val board: ArtefactRef,
    val action: StoryboardAction,
    val grant: ActionGrant,
)

/** Native request inputs verified by the SDK using the declared target and exact linked board cut. */
data class StoryboardNativeSelection(
    val target: TargetRef,
    val binding: BoardCutBinding,
    val actionId: String,
) {
    init {
        require(actionId.isNotBlank())
    }
}

/** Reviewed native action. The portable input has no live Presentation session or media grants. */
data class NativeStoryboardProductionRequest(
    val selection: StoryboardNativeSelection,
    val action: StoryboardAction,
    val grant: ActionGrant,
) {
    init {
        require(action.id == selection.actionId && action.boardRevision == selection.binding.boardRevision)
        require(grant.workspace == selection.target.workspace)
    }
}
