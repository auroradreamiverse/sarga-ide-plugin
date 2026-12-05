package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

/** Validates target-scoped browse and reviewed asset actions before crossing the SDK boundary. */
class AssetService(
    private val sdk: SdkAssetAccess,
) : AssetPort {
    private val comparison = AssetComparison()
    private val saved = SavedAssetCatalogue()

    override fun search(query: AssetQuery): Result<Page<AssetView>> {
        val scope = query.usedBy
        if (scope != null && (!validAsset(scope) || scope.target?.workspace != query.target.workspace)) {
            return assetFailure("asset.selection", "Choose a usage reference in the selected workspace.")
        }
        val selection =
            query.copy(
                text = query.text?.trim()?.takeIf(String::isNotBlank),
                kind = query.kind?.trim()?.takeIf(String::isNotBlank),
                graphUsage = query.graphUsage?.trim()?.takeIf(String::isNotBlank),
            )
        if (scope == null && selection.locations.isNotEmpty()) return saved.search(selection)
        return when (val result = sdk.search(selection)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val page = result.value
                if (page.revision.isBlank() ||
                    page.items.any {
                        !inScope(it, query.target) ||
                            scope?.let { reference -> reference !in it.usedBy } == true
                    }
                ) {
                    assetFailure("asset.scope", "The returned assets do not match the selected target or usage.")
                } else {
                    result
                }
            }
        }
    }

    override fun inspect(asset: ArtefactRef): Result<AssetView> {
        val target = asset.target
        if (target == null ||
            !validAsset(asset)
        ) {
            return assetFailure("asset.selection", "Choose an exact saved asset revision.")
        }
        return when (val result = sdk.inspect(asset)) {
            is Result.Success -> {
                if (result.value.asset == asset && inScope(result.value, target)) {
                    result
                } else {
                    assetFailure("asset.identity", "The returned inspection refers to a different asset revision.")
                }
            }

            is Result.Failure -> {
                if (asset.uri.scheme == "file" && result.diagnostics.isNotEmpty() &&
                    result.diagnostics.all { it.code == "sdk.unsupported" }
                ) {
                    saved.inspect(asset, target)
                } else {
                    result
                }
            }
        }
    }

    override fun convert(request: AssetConversion): Operation<AssetView> {
        if (!approved(request.grant, request.target, "asset.convert")) {
            return AssetConversionOperation.rejected(unapproved())
        }
        if (!validAsset(request.source) || request.source.target?.workspace != request.target.workspace ||
            !verifiedDestination(request)
        ) {
            return AssetConversionOperation.rejected(
                assetFailure("asset.conversion-selection", "Select an exact source, recipe and destination."),
            )
        }
        return AssetConversionOperation(sdk.convert(request), request.target)
    }

    private fun verifiedDestination(request: AssetConversion): Boolean {
        val reviewed = request.reviewedRecipe
        return if (reviewed == null) {
            request.recipe.isNotBlank() && request.destination?.isAbsolute == true
        } else {
            request.source.receiptId != null && request.recipe == reviewed.id && request.destination == null
        }
    }

    override fun compare(
        before: AssetView,
        after: AssetView,
    ): Result<ComparisonView> = comparison.compare(before, after)

    override fun openNative(
        asset: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri> {
        val target = asset.target
        if (target == null || !validAsset(asset) || !approved(grant, target, "asset.open-native")) return unapproved()
        return when (val result = sdk.openNative(asset, grant)) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                if (result.value.isAbsolute) {
                    result
                } else {
                    assetFailure("asset.handoff", "The SDK returned an invalid native editor location.")
                }
            }
        }
    }

    private fun approved(
        grant: ActionGrant,
        target: TargetRef,
        action: String,
    ): Boolean =
        grant.trusted && grant.action == action && grant.workspace == target.workspace &&
            grant.selectionFingerprint.isNotBlank() && grant.selectionFingerprint == target.graphFingerprint &&
            grant.confirmation.isNotBlank()

    private fun unapproved() = assetFailure("asset.unapproved", "Approve the asset action for the selected target.")
}

internal fun validAsset(ref: ArtefactRef): Boolean =
    ref.target != null && ref.uri.isAbsolute && ref.identity.isNotBlank() && ref.format.isNotBlank()

internal fun inScope(
    view: AssetView,
    target: TargetRef,
): Boolean =
    validAsset(view.asset) && view.asset.target == target &&
        (view.dependencies + view.usedBy + view.variants + view.previews).all {
            validAsset(it) && it.target?.workspace == target.workspace
        }
