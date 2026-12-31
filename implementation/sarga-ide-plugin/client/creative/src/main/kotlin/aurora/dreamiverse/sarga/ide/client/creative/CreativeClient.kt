package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelinePort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

@Suppress("TooManyFunctions") // Routes each creative request to its owning service.
class CreativeClient(
    private val artefacts: ArtefactPort,
    private val pipelines: PipelinePort,
    private val assets: AssetPort,
    private val boards: StoryboardPort,
    private val media: MediaPort,
    private val shots: ShotPreviewFlow,
) : CreativeClientApi,
    PipelineSourceClientApi by PipelineSourceClient(pipelines),
    SharedRunAccess by pipelines {
    override val presentation = boards.presentation?.let { PresentationCreativeClient(it, media, artefacts) }

    override fun artefacts(query: ArtefactQuery) = artefacts.browse(query)
    override fun open(ref: ArtefactRef) = artefacts.open(ref)

    override fun project(query: ArtefactProjectionQuery) = artefacts.project(query)

    override fun listPipelines(
        target: TargetRef,
        cursor: String?,
    ) = pipelines.list(target, cursor)
    override fun discoverPipelines(query: PipelineQuery) = pipelines.discover(query)
    override fun pipeline(request: PipelineRequest) = pipelines.graph(request)
    override fun runPipeline(request: PipelineRequest) = pipelines.run(request)
    override fun assets(query: AssetQuery) = assets.search(query)
    override fun asset(ref: ArtefactRef) = assets.inspect(ref)
    override fun convert(request: AssetConversion) = assets.convert(request)
    override fun compareAssets(before: AssetView, after: AssetView) = assets.compare(before, after)
    override fun boards(target: TargetRef, cursor: String?) = boards.boards(target, cursor)
    override fun board(ref: ArtefactRef) = boards.open(ref)
    override fun shot(board: ArtefactRef, id: String) = boards.shot(board, id)
    override fun shotAt(board: ArtefactRef, time: Duration) = boards.shotAt(board, time)

    override fun storyboardActions(selection: StoryboardActionQuery) = boards.actions(selection)

    override fun produceBoard(request: StoryboardProductionRequest) = boards.produce(request)
    override fun runBoard(board: ArtefactRef, grant: ActionGrant) = boards.run(board, grant)
    override fun preview(request: MediaRequest) = media.preview(request)

    override fun renderOptions(request: MediaRequest) = media.renderOptions(request)

    override fun compareMedia(before: MediaView, after: MediaView) = media.compare(before, after)
    override fun seek(view: MediaView, time: Duration) = media.seek(view, time)
    override fun shotPreview(board: ArtefactRef, id: String, time: Duration, media: ArtefactRef?) =
        shots.open(board, id, time, media)
    override fun render(request: MediaRequest) = media.render(request)

    override fun mediaHandoff(selection: MediaHandoffSelection) = media.mediaHandoff(selection)

    override fun openMedia(request: ReviewedMediaHandoff) = media.openMedia(request)

    override fun openNative(ref: ArtefactRef, grant: ActionGrant): Result<Uri> = when (grant.action) {
        "asset.open-native" -> assets.openNative(ref, grant)
        "media.open-native" -> media.openNative(ref, grant)
        else -> creativeFailure("creative.unapproved", "Approve the native asset or media action.")
    }
}
