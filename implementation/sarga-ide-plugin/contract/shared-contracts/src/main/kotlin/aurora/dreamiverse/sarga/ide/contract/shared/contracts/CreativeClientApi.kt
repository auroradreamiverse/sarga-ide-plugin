package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes creative browsing and explicit production requests to both editors. */
@Suppress("TooManyFunctions") // The editor-facing interface groups the creative calls used by both hosts.
interface CreativeClientApi : MediaHandoffAccess {
    fun artefacts(query: ArtefactQuery): Result<Page<ArtefactView>>
    fun open(ref: ArtefactRef): Result<ArtefactView>
    fun discoverPipelines(query: PipelineQuery): Result<Page<PipelineEntry>>
    fun pipeline(request: PipelineRequest): Result<PipelineGraph>
    fun runPipeline(request: PipelineRequest): Operation<PipelineRun>
    fun assets(query: AssetQuery): Result<Page<AssetView>>
    fun asset(ref: ArtefactRef): Result<AssetView>
    fun convert(request: AssetConversion): Operation<AssetView>
    fun compareAssets(before: AssetView, after: AssetView): Result<ComparisonView>
    fun resolveTimeline(request: StoryboardTimelineQuery): Result<StoryboardTimelinePage> =
        Result.failure(listOf(Diagnostic("storyboard.timing-unavailable", "error", "Resolved timing is unavailable.", null, null, null)))

    fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>>
    fun board(ref: ArtefactRef): Result<StoryboardView>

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

    /** Lists production actions for the selected board revision and optional shot. */
    fun storyboardActions(selection: StoryboardActionQuery): Result<List<StoryboardAction>>

    /** Starts the approved SDK action and reports attributable stage outputs. */
    fun produceBoard(request: StoryboardProductionRequest): Operation<List<ArtefactRef>>
    fun runBoard(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>>
    fun renderOptions(request: MediaRenderOptionsQuery): Result<Page<MediaRenderOption>> =
        Result.failure(listOf(Diagnostic("media.render-options-unavailable", "error", "Render options are unavailable.", null, null, null)))

    fun preview(request: MediaRequest): Result<MediaView>
    fun compareMedia(before: MediaView, after: MediaView): Result<ComparisonView>
    fun seek(view: MediaView, time: Duration): Result<MediaView>
    fun shotPreview(board: ArtefactRef, id: String, time: Duration, media: ArtefactRef? = null): Result<MediaView>
    fun render(request: MediaRequest): Operation<RenderResult>
    fun openNative(ref: ArtefactRef, grant: ActionGrant): Result<Uri>
}
