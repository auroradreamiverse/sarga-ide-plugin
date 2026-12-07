package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Workspace-scoped editorial operations and receipts from the standalone Presentation host. */
interface PresentationStoryboardAccess : PresentationStoryboardCatalogue {
    fun resolveTimeline(query: PresentationTimelineQuery): Result<PresentationTimeline>
    fun openView(selection: PresentationViewSelection): Result<PresentationViewRef>
    fun controlPlayback(request: PresentationPlaybackRequest): Result<PresentationPlaybackSnapshot>
    fun exportPlan(selection: PresentationExportSelection): Result<PresentationExportPlan>
    fun export(review: PresentationExportReview): Operation<PresentationReceiptRef>
    fun openReceipt(workspace: WorkspaceRef, ref: PresentationReceiptRef): Result<PresentationReceiptView>
    fun nativeBindings(board: PresentationBoardRef): Result<Map<String, BoardCutBinding>>
}

data class PresentationViewSelection(
    val board: PresentationBoardRef,
    val timing: PresentationTimingSelection? = null,
    val timelineDigest: String? = null,
    val startTick: Long? = null,
) {
    init {
        require(board.boardRevision != null)
        require(timing == null || timing.board == board)
        require((timing == null) == (timelineDigest == null))
        require(timelineDigest == null || isPresentationDigest(timelineDigest))
        require(startTick == null || timing != null)
    }
}

/** The upstream plan records the exact destination and export settings shown for review. */
data class PresentationExportPlan(
    val selection: PresentationExportSelection,
    val planId: String,
    val planRevision: String,
    val inputDigest: String,
    val destination: String,
    val previousOutputDigest: String?,
    val clock: StoryboardClock,
) {
    init {
        require(planId.isNotBlank() && planRevision.isNotBlank() && destination.isNotBlank())
        require(isPresentationDigest(inputDigest))
        require(previousOutputDigest == null || isPresentationDigest(previousOutputDigest))
    }
}

data class PresentationExportSelection(
    val timing: PresentationTimingSelection,
    val timelineDigest: String,
    val selectedRange: StoryboardTickRange,
    val encoding: PresentationExportEncoding,
    val destination: String,
) {
    init {
        require(isPresentationDigest(timelineDigest))
        require(destination.isNotBlank())
    }
}

data class PresentationExportEncoding(
    val container: String,
    val videoCodec: String,
    val width: Int,
    val height: Int,
    val rateNumerator: Int,
    val rateDenominator: Int,
    val audioCodec: String?,
    val audioSampleRate: Int?,
) {
    init {
        require(container.isNotBlank() && videoCodec.isNotBlank())
        require(width > 0 && height > 0 && rateNumerator > 0 && rateDenominator > 0)
        require((audioCodec == null) == (audioSampleRate == null))
        require(audioCodec == null || audioCodec.isNotBlank())
        require(audioSampleRate == null || audioSampleRate > 0)
    }
}

/** Supplies editor approval for the exact plan returned by this host generation. */
data class PresentationExportReview(
    val plan: PresentationExportPlan,
    val grant: ActionGrant,
) {
    init {
        require(grant.workspace == plan.selection.timing.board.session.workspace)
    }
}
