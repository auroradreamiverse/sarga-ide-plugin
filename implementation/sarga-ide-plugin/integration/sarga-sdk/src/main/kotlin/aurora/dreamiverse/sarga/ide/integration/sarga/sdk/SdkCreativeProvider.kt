package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess

internal class SdkCreativeProvider(
    private val channel: SdkConnection,
) : SdkAssetAccess by SdkAssets(channel),
    SdkStoryboardAccess by SdkStoryboards(channel),
    SdkMediaAccess {
    override fun preview(request: MediaRequest): Result<MediaView> = channel.unsupported("typed media preview")

    override fun render(request: MediaRequest): Operation<RenderResult> =
        channel.unsupportedOperation("board or asset rendering with a selected frame range and profile")
}
