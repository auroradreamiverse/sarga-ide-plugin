package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Queries asset provenance and submits a declared import or conversion. */
interface SdkAssetAccess {
    fun search(query: AssetQuery): Result<Page<AssetView>>
    fun inspect(asset: ArtefactRef): Result<AssetView>
    fun convert(request: AssetConversion): Operation<AssetView>
    fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri>
}
