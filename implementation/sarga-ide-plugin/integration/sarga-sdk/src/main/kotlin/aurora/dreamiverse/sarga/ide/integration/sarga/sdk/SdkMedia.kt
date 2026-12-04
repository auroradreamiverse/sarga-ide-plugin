package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

/** Uses the installed IDE endpoint for published media and reviewed render work. */
internal class SdkMedia(
    private val channel: SdkConnection,
) : SdkMediaAccess {
    private val saved = SdkSavedReceipts(channel)

    override fun preview(request: MediaRequest): Result<MediaView> =
        sdkMediaResult {
            val scope = saved.scope(request.target)
            if (scope == null || request.source.receiptId == null) {
                return@sdkMediaResult channel.unsupported("typed media preview")
            }
            val range = request.frameRange()
            if ((request.firstFrame != null || request.lastFrame != null) && range == null) {
                return@sdkMediaResult badRange()
            }
            when (val current = saved.open(scope, request.source)) {
                is Result.Failure -> {
                    current
                }

                is Result.Success -> {
                    SdkMediaPresentation(scope, requests(scope), saved).preview(request, current.value, range)
                }
            }
        }

    override fun renderOptions(request: MediaRequest): Result<List<MediaRenderChoice>> =
        sdkMediaResult {
            val scope = saved.scope(request.target)
            if (scope == null || request.source.receiptId == null) {
                return@sdkMediaResult channel.unsupported("render options for a retained media source")
            }
            when (val source = saved.open(scope, request.source)) {
                is Result.Failure -> source
                is Result.Success -> SdkMediaOptions(requests(scope)).read(request, source.value)
            }
        }

    override fun render(request: MediaRequest): Operation<RenderResult> =
        SdkOperation("media.render") {
            val scope = saved.scope(request.target)
            if (scope == null || request.source.receiptId == null) {
                return@SdkOperation channel.unsupported(
                    "board or asset rendering with a selected frame range and profile",
                )
            }
            if (request.grant?.approvesSdkAction(request.target, "media.render") != true) {
                return@SdkOperation sdkFailure("media.unapproved", "Approve the exact media request before rendering.")
            }
            val range = request.frameRange() ?: return@SdkOperation badRange()
            when (val current = saved.open(scope, request.source)) {
                is Result.Failure -> {
                    current
                }

                is Result.Success -> {
                    SdkMediaRender(scope, requests(scope), request, range).run(this, current.value)
                }
            }
        }

    override fun openNative(
        asset: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri> =
        if (asset.receiptId == null) {
            channel.unsupported("opening media without a retained receipt")
        } else {
            sdkFailure("media.handoff-review", "Review the retained media and qualified native tool before opening it.")
        }

    override fun mediaHandoff(selection: MediaHandoffSelection): Result<MediaHandoffPlan> =
        withHandoff(selection) { it.plan() }

    override fun openMedia(request: ReviewedMediaHandoff): Result<Uri> {
        val selection = request.plan.selection
        val target = selection.source.target
        if (target == null || !request.grant.approvesSdkAction(target, "media.open-native")) {
            return sdkFailure("media.unapproved", "Approve the exact media and native tool before opening it.")
        }
        return withHandoff(selection) { it.open(request.plan) }
    }

    private fun <T> withHandoff(
        selection: MediaHandoffSelection,
        action: (SdkMediaHandoff) -> Result<T>,
    ): Result<T> =
        sdkMediaResult {
            val scope = selection.source.target?.let(saved::scope)
            if (scope == null || selection.source.receiptId == null) {
                return@sdkMediaResult channel.unsupported("native handoff for a retained media selection")
            }
            when (val current = saved.open(scope, selection.source)) {
                is Result.Failure -> current
                is Result.Success -> action(SdkMediaHandoff(scope, requests(scope), selection))
            }
        }

    private fun requests(scope: SdkBuildScope): SdkIdeRequests = channel.ideAt(scope.root).projectRequests(scope.target)
}

internal fun MediaRequest.frameRange(): MediaRange? {
    val first = firstFrame?.takeIf { it >= 0 || renderChoice != null } ?: return null
    val last = lastFrame?.takeIf { it < Long.MAX_VALUE }
    return if (last != null && first <= last) {
        MediaRange("frames", first, last + 1)
    } else {
        null
    }
}

internal fun MediaRange.payload(): Map<String, Any> =
    mapOf("unit" to unit, "start" to start, "endExclusive" to endExclusive)

private fun badRange() = sdkFailure("media.range", "Choose an ordered frame range.")

@Suppress("TooGenericExceptionCaught")
private inline fun <T> sdkMediaResult(action: () -> Result<T>): Result<T> =
    try {
        action()
    } catch (failure: Exception) {
        sdkFailure("sdk.media", failure, "The selected Sarga SDK could not answer the media request.")
    }
