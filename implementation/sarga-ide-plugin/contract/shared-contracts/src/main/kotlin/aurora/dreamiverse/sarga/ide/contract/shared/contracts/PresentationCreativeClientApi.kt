package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Workspace-scoped storyboard actions shared by both editor adapters. */
interface PresentationCreativeClientApi {
    fun boards(workspace: WorkspaceRef, cursor: String?): Result<Page<StoryboardView>>
    fun board(ref: PresentationBoardRef): Result<StoryboardView>
    fun shot(board: PresentationBoardRef, id: String): Result<StoryboardShot>
    fun shotAt(board: PresentationBoardRef, time: Duration): Result<StoryboardShot>
    fun timeline(query: PresentationTimelineQuery): Result<PresentationTimeline>
    fun openView(board: PresentationBoardRef, id: String? = null, playback: Boolean = false): Result<PresentationViewRef>
    fun controlPlayback(request: PresentationPlaybackRequest): Result<PresentationPlaybackSnapshot>
    fun exportPlan(selection: PresentationExportSelection): Result<PresentationExportPlan>
    fun export(review: PresentationExportReview): Operation<PresentationReceiptRef>
    fun openReceipt(query: StoryboardReceiptQuery): Result<StoryboardReceiptOutput>
}
