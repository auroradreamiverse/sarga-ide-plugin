package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Workspace-scoped browse and open contract for the editor service and Presentation provider. */
interface PresentationStoryboardCatalogue {
    fun boards(workspace: WorkspaceRef, cursor: String?): Result<Page<StoryboardView>>
    fun open(board: PresentationBoardRef): Result<StoryboardView>
}

/** Editor service for exact Presentation board selections and reviewed outputs. */
interface PresentationStoryboardPort : PresentationStoryboardCatalogue {
    fun shot(board: PresentationBoardRef, id: String): Result<StoryboardShot>
    fun shotAt(board: PresentationBoardRef, time: Duration): Result<StoryboardShot>
    fun timeline(query: PresentationTimelineQuery): Result<PresentationTimeline>
    fun openView(selection: PresentationViewSelection): Result<PresentationViewRef>
    fun controlPlayback(request: PresentationPlaybackRequest): Result<PresentationPlaybackSnapshot>
    fun exportPlan(selection: PresentationExportSelection): Result<PresentationExportPlan>
    fun export(review: PresentationExportReview): Operation<PresentationReceiptRef>
}

/** Reads board and shot contexts and runs named eligible storyboard workflows. */
interface StoryboardPort {
    val presentation: PresentationStoryboardPort? get() = null

    fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>>
    fun open(board: ArtefactRef): Result<StoryboardView>

    /** Selects a shot by its exact entry identity. */
    fun shot(
        board: ArtefactRef,
        id: String,
    ): Result<StoryboardShot>

    /** Selects the shot covering the supplied resolved timeline position. */
    fun shotAt(
        board: ArtefactRef,
        time: Duration,
    ): Result<StoryboardShot>

    /** Lists the SDK actions for the reviewed board and optional shot. */
    fun actions(selection: StoryboardActionQuery): Result<List<StoryboardAction>>

    /** Submits the exact reviewed action and returns its retained output references. */
    fun produce(request: StoryboardProductionRequest): Operation<List<ArtefactRef>>
    fun run(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>>
}
