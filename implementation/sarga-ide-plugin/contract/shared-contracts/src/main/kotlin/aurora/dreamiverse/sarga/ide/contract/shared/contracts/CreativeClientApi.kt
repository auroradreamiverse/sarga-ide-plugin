package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Exposes creative browsing and explicit production requests to both editors. */
interface CreativeClientApi {
    fun artefacts(query: ArtefactQuery): Result<Page<ArtefactView>>
    fun open(ref: ArtefactRef): Result<ArtefactView>
    fun discoverPipelines(query: PipelineQuery): Result<Page<PipelineEntry>>
    fun pipeline(request: PipelineRequest): Result<PipelineGraph>
    fun runPipeline(request: PipelineRequest): Operation<PipelineRun>
    fun assets(query: AssetQuery): Result<Page<AssetView>>
    fun asset(ref: ArtefactRef): Result<AssetView>
    fun convert(request: AssetConversion): Operation<AssetView>
    fun compareAssets(before: AssetView, after: AssetView): Result<ComparisonView>
    fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>>
    fun board(ref: ArtefactRef): Result<StoryboardView>
    fun shot(board: ArtefactRef, id: String): Result<StoryboardShot>
    fun shotAt(board: ArtefactRef, time: Duration): Result<StoryboardShot>
    fun runBoard(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>>
    fun preview(request: MediaRequest): Result<MediaView>
    fun compareMedia(before: MediaView, after: MediaView): Result<ComparisonView>
    fun seek(view: MediaView, time: Duration): Result<MediaView>
    fun shotPreview(board: ArtefactRef, id: String, time: Duration, media: ArtefactRef? = null): Result<MediaView>
    fun render(request: MediaRequest): Operation<RenderResult>
    fun openNative(ref: ArtefactRef, grant: ActionGrant): Result<Uri>
}
