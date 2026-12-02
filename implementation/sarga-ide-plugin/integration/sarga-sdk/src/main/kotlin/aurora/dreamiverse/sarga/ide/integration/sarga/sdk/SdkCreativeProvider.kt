package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

internal class SdkCreativeProvider(private val channel: SdkConnection) :
    SdkAssetAccess, SdkStoryboardAccess, SdkMediaAccess {
    override fun search(query: AssetQuery): Result<Page<AssetView>> =
        channel.unsupported("typed asset discovery")

    override fun inspect(asset: ArtefactRef): Result<AssetView> =
        channel.unsupported("native asset inspection")

    override fun convert(request: AssetConversion): Operation<AssetView> =
        channel.unsupportedOperation("native asset import or conversion")

    override fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri> =
        channel.unsupported("opening the selected asset in a configured native editor")

    override fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>> =
        channel.unsupported("typed storyboard catalogue")

    override fun openBoard(board: ArtefactRef): Result<StoryboardView> =
        channel.unsupported("resolved storyboard inspection")

    override fun run(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>> =
        channel.unsupportedOperation("board-scoped storyboard production")

    override fun preview(request: MediaRequest): Result<MediaView> =
        channel.unsupported("typed media preview")

    override fun render(request: MediaRequest): Operation<RenderResult> =
        channel.unsupportedOperation("board or asset rendering with a selected frame range and profile")

}
