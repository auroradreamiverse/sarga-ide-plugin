package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Searches and inspects assets and delegates supported asset operations. */
interface AssetPort {
    fun search(query: AssetQuery): Result<Page<AssetView>>
    fun inspect(asset: ArtefactRef): Result<AssetView>
    fun convert(request: AssetConversion): Operation<AssetView>
    fun compare(before: AssetView, after: AssetView): Result<ComparisonView>
    fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri>
}
