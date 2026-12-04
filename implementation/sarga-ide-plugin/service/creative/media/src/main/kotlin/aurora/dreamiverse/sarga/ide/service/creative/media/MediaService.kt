package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderOptionsQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaOpen
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri

class MediaService(private val sdk: SdkMediaAccess) : MediaPort {
    private val saved = SavedMedia()
    private val playback = MediaPlayback()

    override fun preview(request: MediaRequest): Result<MediaView> {
        if (!selected(request)) return wrongSelection()
        val native = sdk.preview(request)
        val result =
            if (localSelection(request) && unavailablePreview(native)) {
                saved.preview(request.source)
            } else {
                native
            }
        return when (result) {
            is Result.Failure -> {
                result
            }

            is Result.Success -> {
                val view = result.value
                val time = request.time
                when {
                    !validView(view) || !matchesMediaSelection(view, request) -> wrongSelection()
                    view.kind == "media" -> saved.present(view, time, playback)
                    time != null && view.position != time -> playback.seek(view, time)
                    else -> result
                }
            }
        }
    }

    override fun seek(view: MediaView, time: Duration): Result<MediaView> =
        if (validView(view)) playback.seek(view, time) else wrongSelection()

    override fun compare(before: MediaView, after: MediaView): Result<ComparisonView> =
        if (validView(before) && validView(after)) playback.align(before, after) else wrongSelection()

    override fun renderOptions(request: MediaRenderOptionsQuery) =
        if (request.source.target == request.target && request.source.receiptId != null) sdk.renderOptions(request) else wrongSelection()

    override fun render(request: MediaRequest): Operation<RenderResult> {
        if (!approved(request.grant, request.target, "media.render")) return MediaRenderOperation.rejected(unapproved())
        if (!selected(request)) return MediaRenderOperation.rejected(wrongSelection())
        return MediaRenderOperation(sdk.render(request), request)
    }

    override fun savedFrame(selection: SavedMediaSelection) =
        if (selection.source.receiptId != null && validMediaRef(selection.source)) sdk.savedFrame(selection) else wrongSelection()

    override fun planMediaOpen(query: MediaHandoffQuery) =
        if (query.selection.source.receiptId != null && validMediaRef(query.selection.source)) sdk.planMediaOpen(query) else wrongSelection()

    override fun openReviewedMedia(request: ReviewedMediaOpen): Result<Uri> {
        val source = request.plan.query.selection.source
        val target = source.target
        if (target == null || !validMediaRef(source)) return wrongSelection()
        if (!approved(request.grant, target, "media.open-native")) return unapproved()
        return sdk.openReviewedMedia(request)
    }

    override fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri> {
        val target = asset.target
        if (target == null || !validMediaRef(asset)) return wrongSelection()
        if (!approved(grant, target, "media.open-native")) return unapproved()
        return when (val handoff = sdk.openNative(asset, grant)) {
            is Result.Failure -> handoff
            is Result.Success -> if (handoff.value.isAbsolute) handoff
                else mediaFailure("media.handoff", "The SDK returned an invalid native media location.")
        }
    }

    private fun selected(request: MediaRequest): Boolean {
        val first = request.firstFrame
        val last = request.lastFrame
        return validMediaRef(request.source) && request.source.target == request.target &&
            request.variant?.isBlank() != true && request.profile?.isBlank() != true && request.time?.isNegative != true &&
            if (first == null) last == null else last != null && first in 0..last && last < Long.MAX_VALUE
    }

    private fun localSelection(request: MediaRequest): Boolean =
        request.source.uri.scheme == "file" && request.variant == null && request.profile == null && request.firstFrame == null

    private fun validView(view: MediaView): Boolean {
        val target = view.source.target ?: return false
        val duration = view.duration
        return validMediaRef(view.source) && view.kind.isNotBlank() && view.capabilities.revision.isNotBlank() &&
            duration?.isNegative != true && view.resource?.isAbsolute != false &&
            view.position?.let { !it.isNegative && duration != null && it <= duration } != false &&
            view.preview?.let { validMediaRef(it) && it.target == target && it.uri == view.resource } != false &&
            view.variants.all { validMediaRef(it) && it.target == target }
    }

    private fun approved(grant: ActionGrant?, target: TargetRef, action: String): Boolean =
        grant != null && grant.trusted && grant.action == action && grant.workspace == target.workspace &&
            grant.selectionFingerprint.isNotBlank() && grant.selectionFingerprint == target.graphFingerprint &&
            grant.confirmation.isNotBlank()

    private fun wrongSelection() = mediaFailure("media.selection", "Choose the exact source, output selection and time or frame range.")

    private fun unapproved() = mediaFailure("media.unapproved", "Approve the media action for the selected target.")
}

private fun unavailablePreview(result: Result<MediaView>): Boolean =
    result is Result.Failure && result.diagnostics.isNotEmpty() &&
        result.diagnostics.all { it.code == "sdk.unsupported" }

private fun matchesMediaSelection(
    view: MediaView,
    request: MediaRequest,
): Boolean =
    view.source == request.source && view.variant == request.variant &&
        (request.profile == null || view.profile == request.profile)

internal fun validMediaRef(ref: ArtefactRef): Boolean =
    ref.target != null && ref.uri.isAbsolute && ref.identity.isNotBlank() && ref.format.isNotBlank()

internal fun mediaDiagnostic(code: String, message: String, severity: String = "error") =
    Diagnostic(code, severity, message, null, null, null)

internal fun mediaFailure(code: String, message: String) = Result.Failure(listOf(mediaDiagnostic(code, message)))
