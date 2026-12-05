package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes creative browsing and explicit production requests to both editors. */
@Suppress("TooManyFunctions") // The editor-facing interface groups the creative calls used by both hosts.
interface CreativeClientApi : ArtefactProjectionAccess {
    fun artefacts(query: ArtefactQuery): Result<Page<ArtefactView>>
    fun open(ref: ArtefactRef): Result<ArtefactView>
    fun discoverPipelines(query: PipelineQuery): Result<Page<PipelineEntry>>
    fun pipeline(request: PipelineRequest): Result<PipelineGraph>
    fun runPipeline(request: PipelineRequest): Operation<PipelineRun>

    /** Validates the selected saved pipeline definition without starting a run. */
    fun validatePipelineSource(source: PipelineSourceSelection): Result<List<Diagnostic>> =
        pipelineSourceUnavailable("validation")

    /** Converts the exact reviewed pipeline definition. */
    fun convertPipelineSource(
        selection: PipelineConversionSelection,
        grant: ActionGrant,
    ): Result<ArtefactRef> = pipelineSourceUnavailable("conversion")

    fun assets(query: AssetQuery): Result<Page<AssetView>>
    fun asset(ref: ArtefactRef): Result<AssetView>
    fun convert(request: AssetConversion): Operation<AssetView>
    fun compareAssets(before: AssetView, after: AssetView): Result<ComparisonView>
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
    fun preview(request: MediaRequest): Result<MediaView>

    /** Reads the SDK's products or reviews the selected frame interval. */
    fun renderOptions(request: MediaRequest): Result<List<MediaRenderChoice>>

    fun compareMedia(before: MediaView, after: MediaView): Result<ComparisonView>
    fun seek(view: MediaView, time: Duration): Result<MediaView>
    fun shotPreview(board: ArtefactRef, id: String, time: Duration, media: ArtefactRef? = null): Result<MediaView>
    fun render(request: MediaRequest): Operation<RenderResult>
    fun openNative(ref: ArtefactRef, grant: ActionGrant): Result<Uri>

    /** Reviews a retained media selection and its qualified native application. */
    fun mediaHandoff(selection: MediaHandoffSelection): Result<MediaHandoffPlan>

    /** Opens the exact approved media selection in the reviewed application. */
    fun openMedia(request: ReviewedMediaHandoff): Result<Uri>
}
