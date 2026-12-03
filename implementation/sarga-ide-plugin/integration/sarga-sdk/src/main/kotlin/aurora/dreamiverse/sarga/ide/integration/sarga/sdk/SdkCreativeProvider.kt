package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkStoryboardAccess

internal class SdkCreativeProvider(
    channel: SdkConnection,
    private val assets: SdkAssets = SdkAssets(channel),
    private val media: SdkMedia = SdkMedia(channel),
) : SdkAssetAccess by assets,
    SdkStoryboardAccess by SdkStoryboards(channel),
    SdkMediaAccess by media {
    override fun openNative(
        asset: ArtefactRef,
        grant: ActionGrant,
    ) = if (grant.action == "media.open-native") media.openNative(asset, grant) else assets.openNative(asset, grant)
}
