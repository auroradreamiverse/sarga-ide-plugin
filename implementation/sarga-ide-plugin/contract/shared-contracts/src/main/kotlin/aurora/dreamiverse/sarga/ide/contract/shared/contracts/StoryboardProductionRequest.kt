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
    val selection: StoryboardActionSelection? = null,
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
 */
data class StoryboardAction(
    val id: String,
    val revision: String,
    val boardRevision: String,
    val shotId: String?,
    val profile: String,
    val producingTarget: String,
    val prerequisites: List<Diagnostic>,
    val reviewPlan: StoryboardActionReview? = null,
    val selection: StoryboardActionContext? = null,
)

data class StoryboardActionReview(val planId: String, val planRevision: String)

data class StoryboardActionSelection(
    val actionId: String,
    val actionRevision: String,
    val profileId: String,
    val profileRevision: String,
    val shotIds: List<String> = emptyList(),
    val entryIds: List<String> = emptyList(),
    val sequenceId: String? = null,
    val outputFormat: String? = null,
)

data class StoryboardActionContext(
    val boardId: String,
    val boardRevision: String,
    val targetId: String,
    val workflowRef: String,
    val graphRevision: String,
    val profileId: String,
    val profileRevision: String,
    val inputRevision: String,
    val shotIds: List<String>,
    val entryIds: List<String>,
    val producerBindings: Map<String, String>,
    val nativeSequence: StoryboardNativeSequence? = null,
)

/** A single reviewed Unreal production option, including its materialized project and native clock. */
data class StoryboardNativeSequence(
    val stageKind: String,
    val projectReceiptId: String,
    val projectRevision: String,
    val engineRevision: String,
    val sequenceId: String,
    val sequenceRevision: String,
    val projectId: String,
    val profileId: String,
    val profileRevision: String,
    val sequenceObject: String,
    val mapObject: String,
    val presetObject: String,
    val outputFormat: String,
    val outputFormatVersion: Int,
    val startTick: Long,
    val endTickExclusive: Long,
    val ticksPerSecond: Long,
    val originTick: Long,
    val shotRevisions: Map<String, String>,
    val entryRevisions: Map<String, String>,
    val timing: StoryboardNativeClockMapping? = null,
)

data class StoryboardNativeClockMapping(
    val profileId: String,
    val profileRevision: String,
    val sequenceOriginTick: Long,
    val boardOriginTick: Long,
    val sequenceTicks: Long,
    val boardTicks: Long,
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
