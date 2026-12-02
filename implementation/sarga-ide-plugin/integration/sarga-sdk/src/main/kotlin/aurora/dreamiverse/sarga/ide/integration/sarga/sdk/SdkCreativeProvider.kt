package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkPipelineAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

internal class SdkCreativeProvider(private val channel: SdkConnection) :
    SdkArtefactAccess, SdkPipelineAccess, SdkAssetAccess, SdkStoryboardAccess, SdkMediaAccess {
    override fun browse(query: ArtefactQuery): Result<Page<ArtefactView>> =
        channel.unsupported("structured artefact inspection")

    override fun open(ref: ArtefactRef): Result<ArtefactView> =
        channel.unsupported("structured artefact inspection")

    override fun graph(request: PipelineRequest): Result<PipelineGraph> =
        channel.unsupported("a resolved pipeline graph or stage-level run")

    override fun run(request: PipelineRequest): Operation<PipelineRun> =
        channel.unsupportedOperation("a resolved pipeline graph or stage-level run")

    override fun search(query: AssetQuery): Result<Page<AssetView>> =
        channel.unsupported("typed asset operations")

    override fun inspect(asset: ArtefactRef): Result<AssetView> =
        channel.unsupported("typed asset operations")

    override fun convert(request: AssetConversion): Operation<AssetView> =
        channel.unsupportedOperation("typed asset operations")

    override fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri> =
        channel.unsupported("typed asset operations")

    override fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>> =
        channel.unsupported("typed storyboard operations")

    override fun openBoard(board: ArtefactRef): Result<StoryboardView> =
        channel.unsupported("typed storyboard operations")

    override fun run(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>> =
        channel.unsupportedOperation("typed storyboard operations")

    override fun preview(request: MediaRequest): Result<MediaView> =
        channel.unsupported("typed media operations")

    override fun render(request: MediaRequest): Operation<RenderResult> =
        channel.unsupportedOperation("typed media operations")

}
