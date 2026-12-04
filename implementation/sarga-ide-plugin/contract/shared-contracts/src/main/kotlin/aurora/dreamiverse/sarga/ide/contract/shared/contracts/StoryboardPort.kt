package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads board and shot contexts and runs named eligible storyboard workflows. */
interface StoryboardPort {
    fun resolveTimeline(request: StoryboardTimelineQuery): Result<StoryboardTimelinePage> =
        Result.failure(listOf(Diagnostic("storyboard.timing-unavailable", "error", "Resolved timing is unavailable.", null, null, null)))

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
    fun actions(selection: StoryboardActionQuery): Result<List<StoryboardAction>> = Result.success(emptyList())

    /** Submits the exact reviewed action and returns its retained output references. */
    fun produce(request: StoryboardProductionRequest): Operation<List<ArtefactRef>> = run(request.board, request.grant)
    fun run(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>>
}
