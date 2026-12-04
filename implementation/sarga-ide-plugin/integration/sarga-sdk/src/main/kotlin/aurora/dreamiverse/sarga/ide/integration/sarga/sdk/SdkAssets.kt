package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/** Uses the installed CLI for scoped asset inventory, recipe review and application. */
internal class SdkAssets(
    private val channel: SdkConnection,
) : SdkAssetAccess {
    private val saved = SdkSavedReceipts(channel)

    override fun search(query: AssetQuery): Result<Page<AssetView>> =
        sdkAssetResult {
            val scope = saved.scope(query.target) ?: return@sdkAssetResult channel.unsupported("typed asset discovery")
            if (query.usedBy !=
                null
            ) {
                return@sdkAssetResult channel.unsupported("asset usage by a specific output receipt")
            }
            val request =
                mapOf(
                    "name" to query.text,
                    "nativeType" to query.kind,
                    "graphUsage" to query.graphUsage,
                    "operationId" to query.operationId,
                    "version" to query.version,
                    "toolProfileId" to query.profileId,
                    "producerId" to query.producerId,
                    "cursor" to query.cursor,
                ).filterValues { it != null }.mapValues { checkNotNull(it.value) }
            val requests = channel.ideAt(scope.root).projectRequests(scope.target)
            when (val result = requests.query("assets.search", request)) {
                is Result.Failure -> {
                    result
                }

                is Result.Success -> {
                    val page = result.value
                    val records = SdkAssetRecords(scope, query.target)
                    Result.success(
                        Page(
                            page.items("items").map { records.asset(it) },
                            page.assetCursor(),
                            sdkIdeText(page, "revision"),
                        ),
                    )
                }
            }
        }

    override fun inspect(asset: ArtefactRef): Result<AssetView> =
        sdkAssetResult {
            val target = checkNotNull(asset.target)
            val scope = saved.scope(target)
            if (scope == null ||
                asset.receiptId == null
            ) {
                return@sdkAssetResult channel.unsupported("native asset inspection")
            }
            val requests = channel.ideAt(scope.root).projectRequests(scope.target)
            when (val result = requests.query("assets.inspect", asset.selection())) {
                is Result.Failure -> {
                    result
                }

                is Result.Success -> {
                    val view = SdkAssetRecords(scope, target).asset(result.value, asset)
                    if (view.metadata["availability"] == "current") {
                        when (val choices = recipes(requests, asset)) {
                            is Result.Failure -> {
                                Result.success(
                                    view.copy(
                                        diagnostics =
                                            (
                                                view.diagnostics +
                                                    choices.diagnostics
                                            ).distinct(),
                                    ),
                                )
                            }

                            is Result.Success -> {
                                Result.success(view.copy(recipes = choices.value))
                            }
                        }
                    } else {
                        Result.success(view)
                    }
                }
            }
        }

    override fun convert(request: AssetConversion): Operation<AssetView> =
        SdkOperation("asset.convert") {
            val exact =
                request.reviewedRecipe ?: return@SdkOperation channel.unsupported("native asset import or conversion")
            if (!request.grant.approvesSdkAction(request.target, "asset.convert")) {
                return@SdkOperation sdkFailure("asset.unapproved", "Approve the exact source, recipe and destination.")
            }
            val scope =
                saved.scope(request.target)
                    ?: return@SdkOperation channel.unsupported("native asset import or conversion")
            val reviewedSource = request.source.target == request.target && request.source.receiptId != null
            val reviewedDestination = request.recipe == exact.id && request.destination == null
            if (!reviewedSource || !reviewedDestination || exact.prerequisites.isNotEmpty()) {
                return@SdkOperation sdkFailure(
                    "asset.recipe-selection",
                    "Review the current SDK recipe and its prerequisites.",
                )
            }
            when (val current = saved.open(scope, request.source)) {
                is Result.Failure -> {
                    current
                }

                is Result.Success -> {
                    val requests = channel.ideAt(scope.root).projectRequests(scope.target)
                    SdkAssetApplication(scope, requests, request, exact).execute(this)
                }
            }
        }

    override fun openNative(
        asset: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri> =
        sdkAssetResult {
            val target = checkNotNull(asset.target)
            val scope = saved.scope(target)
            if (scope == null || asset.receiptId == null) {
                return@sdkAssetResult channel.unsupported("opening the selected asset in a configured native editor")
            }
            if (!grant.approvesSdkAction(target, "asset.open-native")) {
                return@sdkAssetResult sdkFailure(
                    "asset.unapproved",
                    "Approve the exact asset for the configured native editor.",
                )
            }
            when (val current = saved.open(scope, asset)) {
                is Result.Failure -> current
                is Result.Success -> editorHandoff(scope, current.value.ref)
            }
        }

    private fun editorHandoff(
        scope: SdkBuildScope,
        asset: ArtefactRef,
    ): Result<Uri> {
        val requests = channel.ideAt(scope.root).projectRequests(scope.target)
        val receiptId = checkNotNull(asset.receiptId)
        val payload =
            mapOf(
                "receiptId" to receiptId,
                "expectedDigest" to asset.identity,
                "toolProfileId" to "unreal-editor",
                "review" to assetReview(receiptId, asset.identity),
            )
        return when (val started = requests.start("assets.editor.open", payload)) {
            is Result.Failure -> {
                started
            }

            is Result.Success -> {
                val operation = started.value
                val completed = operation.observe {}
                if (sdkIdeText(completed, "status") != "ok") {
                    Result.failure(sdkIdeDiagnostics(completed))
                } else {
                    val result = completed.required("result")
                    Result.success(editorLocator(scope, asset, operation.id, result))
                }
            }
        }
    }

    private fun editorLocator(
        scope: SdkBuildScope,
        asset: ArtefactRef,
        operationId: String,
        result: JsonNode,
    ): Uri {
        val receipt = result.required("receipt")
        require(
            sdkIdeText(result, "operationId") == operationId &&
                sdkIdeText(result, "toolProfileId") == "unreal-editor" &&
                sdkIdeText(receipt, "receiptId") == asset.receiptId &&
                sdkIdeText(receipt, "digest") == asset.identity,
        ) { "Sarga opened a different receipt or editor profile." }
        val uri = URI.create(sdkIdeText(result, "nativeUri"))
        val locator = Path.of(uri)
        val lease = scope.root.resolve(".sarga/editor-handoffs").resolve(operationId)
        require(
            Files.isRegularFile(locator, NOFOLLOW_LINKS) && locator.toRealPath() == locator &&
                (locator.startsWith(lease) || uri == asset.uri),
        ) { "Sarga returned an unrelated native editor locator." }
        return locator.toUri()
    }

    private fun recipes(
        requests: SdkIdeRequests,
        asset: ArtefactRef,
    ): Result<List<AssetRecipe>> {
        val items = linkedMapOf<String, AssetRecipe>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var revision: String? = null
        do {
            val result =
                requests.query(
                    "assets.recipes.list",
                    asset.selection() + cursor?.let { mapOf("cursor" to it) }.orEmpty(),
                )
            when (result) {
                is Result.Failure -> {
                    return result
                }

                is Result.Success -> {
                    val page = result.value
                    val pin = sdkIdeText(page, "revision")
                    require(revision == null || revision == pin) { "Sarga changed the current asset recipe page." }
                    revision = pin
                    for (record in page.items("items")) {
                        val recipe = sdkAssetRecipe(record)
                        require(items.putIfAbsent(recipe.id, recipe) == null) { "Sarga repeated an asset recipe." }
                    }
                    cursor = page.assetCursor()
                    require(cursor == null || seen.add(cursor)) { "Sarga repeated an asset recipe cursor." }
                }
            }
        } while (cursor != null)
        return Result.success(items.values.toList())
    }
}

private fun JsonNode.assetCursor(): String? = if (hasNonNull("nextCursor")) sdkIdeText(this, "nextCursor") else null

internal fun ArtefactRef.selection(): Map<String, String> =
    mapOf("assetId" to checkNotNull(receiptId), "assetRevision" to identity)

internal fun assetReview(
    id: String,
    revision: String,
): Map<String, String> =
    mapOf("planId" to id, "planRevision" to revision, "authorizationRef" to UUID.randomUUID().toString())

@Suppress("TooGenericExceptionCaught")
private inline fun <T> sdkAssetResult(action: () -> Result<T>): Result<T> =
    try {
        action()
    } catch (failure: Exception) {
        sdkFailure("sdk.asset", failure, "The selected Sarga SDK could not answer the asset request.")
    }
