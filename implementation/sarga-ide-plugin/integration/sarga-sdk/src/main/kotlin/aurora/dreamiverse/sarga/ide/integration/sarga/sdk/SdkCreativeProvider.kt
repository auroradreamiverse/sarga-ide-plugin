package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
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

internal class SdkCreativeProvider(
    private val channel: SdkConnection,
) : SdkAssetAccess by SdkAssets(channel),
    SdkStoryboardAccess,
    SdkMediaAccess {
    override fun boards(
        target: TargetRef,
        cursor: String?,
    ): Result<Page<StoryboardView>> = channel.unsupported("typed storyboard catalogue")

    override fun openBoard(board: ArtefactRef): Result<StoryboardView> =
        channel.unsupported("resolved storyboard inspection")

    override fun run(
        board: ArtefactRef,
        grant: ActionGrant,
    ): Operation<List<ArtefactRef>> = channel.unsupportedOperation("board-scoped storyboard production")

    override fun preview(request: MediaRequest): Result<MediaView> = channel.unsupported("typed media preview")

    override fun render(request: MediaRequest): Operation<RenderResult> =
        channel.unsupportedOperation("board or asset rendering with a selected frame range and profile")
}
