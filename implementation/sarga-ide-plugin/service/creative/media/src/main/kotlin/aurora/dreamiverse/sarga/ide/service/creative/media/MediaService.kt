package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkMediaAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef

class MediaService(
    private val sdk: SdkMediaAccess? = null,
    private val presentation: PresentationStoryboardPort? = null,
    private val artefacts: ArtefactPort? = null,
) : MediaPort {
    private val saved = SavedMedia()
    private val playback = MediaPlayback()

    override fun preview(request: MediaRequest): Result<MediaView> {
        if (!selected(request)) return wrongSelection()
        val native = sdk?.preview(request) ?: sdkUnavailable()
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

    override fun presentationView(selection: PresentationViewSelection): Result<PresentationViewRef> =
        presentation?.openView(selection) ?: presentationUnavailable()

    override fun presentationPreview(workspace: WorkspaceRef, ref: PresentationReceiptRef): Result<PresentationReceiptView> {
        if (ref.ownerKind != StoryboardReceiptOwner.PRESENTATION || workspace.root != ref.workspace) return wrongSelection()
        return when (val result = artefacts?.openStoryboardReceipt(StoryboardReceiptQuery(workspace, ref))) {
            null -> presentationUnavailable()
            is Result.Failure -> result
            is Result.Success -> when (val opened = result.value) {
                is StoryboardReceiptOutput.Presentation -> Result.success(opened.view)
                is StoryboardReceiptOutput.Sdk -> wrongSelection()
            }
        }
    }

    override fun seek(view: MediaView, time: Duration): Result<MediaView> =
        if (validView(view)) playback.seek(view, time) else wrongSelection()

    override fun compare(before: MediaView, after: MediaView): Result<ComparisonView> =
        if (validView(before) && validView(after)) playback.align(before, after) else wrongSelection()

    override fun renderOptions(request: MediaRequest): Result<List<MediaRenderChoice>> =
        if (request.savedFrame == null && selected(request)) sdk?.renderOptions(request) ?: sdkUnavailable() else wrongSelection()

    override fun render(request: MediaRequest): Operation<RenderResult> {
        if (!approved(request.grant, request.target, "media.render")) return MediaRenderOperation.rejected(unapproved())
        if (request.savedFrame != null || !selected(request)) return MediaRenderOperation.rejected(wrongSelection())
        val sdk = sdk ?: return MediaRenderOperation.rejected(sdkUnavailable())
        return MediaRenderOperation(sdk.render(request), request)
    }

    override fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri> {
        val target = asset.target
        if (target == null || !validMediaRef(asset)) return wrongSelection()
        if (!approved(grant, target, "media.open-native")) return unapproved()
        return when (val handoff = sdk?.openNative(asset, grant) ?: return sdkUnavailable()) {
            is Result.Failure -> handoff
            is Result.Success -> if (handoff.value.isAbsolute) handoff
                else mediaFailure("media.handoff", "The SDK returned an invalid native media location.")
        }
    }

    override fun mediaHandoff(selection: MediaHandoffSelection): Result<MediaHandoffPlan> {
        val source = selection.source
        val validFrame = selection.frame?.let(::validSavedMediaFrame) ?: true
        return if (source.target != null && validMediaRef(source) && validFrame) {
            sdk?.mediaHandoff(selection) ?: sdkUnavailable()
        } else {
            wrongSelection()
        }
    }

    override fun openMedia(request: ReviewedMediaHandoff): Result<Uri> {
        val target = request.plan.selection.source.target ?: return wrongSelection()
        return when {
            !approved(request.grant, target, "media.open-native") -> {
                unapproved()
            }

            request.plan.review == null || request.plan.tools.size != 1 || request.plan.prerequisites.isNotEmpty() -> {
                mediaFailure(
                    "media.handoff-review",
                    "Review the retained media and qualified native tool before opening it.",
                )
            }

            else -> {
                sdk?.openMedia(request) ?: sdkUnavailable()
            }
        }
    }

    private fun selected(request: MediaRequest): Boolean {
        val first = request.firstFrame
        val last = request.lastFrame
        val frame = request.savedFrame
        if (frame != null && !validSavedMediaFrame(frame)) return false
        return validMediaRef(request.source) && request.source.target == request.target &&
            request.variant?.isBlank() != true &&
            request.profile?.isBlank() != true &&
            request.time?.isNegative != true &&
            if (first == null) {
                last == null
            } else {
                frame == null && last != null && (first >= 0 || request.renderChoice != null) &&
                    first <= last && last < Long.MAX_VALUE
            }
    }

    private fun localSelection(request: MediaRequest): Boolean =
        request.source.uri.scheme == "file" && request.variant == null && request.profile == null &&
            request.firstFrame == null && request.savedFrame == null

    private fun validView(view: MediaView): Boolean {
        val target = view.source.target ?: return false
        val duration = view.duration
        return validMediaRef(view.source) && view.kind.isNotBlank() && view.capabilities.revision.isNotBlank() &&
            duration?.isNegative != true && view.resource?.isAbsolute != false &&
            view.position?.let { !it.isNegative && duration != null && it <= duration } != false &&
            view.preview?.let { validMediaRef(it) && it.target == target && it.uri == view.resource } != false &&
            view.variants.all { validMediaRef(it) && it.target == target }
    }
}

private fun validSavedMediaFrame(frame: SavedMediaFrame): Boolean =
    frame.ordinal >= 0 && listOfNotNull(frame.pass, frame.profile, frame.product).none(String::isBlank)

private fun approved(grant: ActionGrant?, target: TargetRef, action: String): Boolean =
    grant != null && grant.trusted && grant.action == action && grant.workspace == target.workspace &&
        grant.selectionFingerprint.isNotBlank() && grant.selectionFingerprint == target.graphFingerprint &&
        grant.confirmation.isNotBlank()

private fun wrongSelection() = mediaFailure("media.selection", "Choose the exact source, output selection and time or frame range.")

private fun unapproved() = mediaFailure("media.unapproved", "Approve the media action for the selected target.")

private fun presentationUnavailable() =
    mediaFailure("media.presentation-unavailable", "Open the media through the workspace's Presentation provider.")

private fun sdkUnavailable() = mediaFailure("media.sdk-unavailable", "Select an installed Sarga SDK for this media.")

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
    ref.target != null && ref.uri.isAbsolute && ref.identity.isNotBlank() && ref.format.isNotBlank() &&
        ref.storyboardReceipt?.ownerKind != StoryboardReceiptOwner.PRESENTATION

internal fun mediaDiagnostic(code: String, message: String, severity: String = "error") =
    Diagnostic(code, severity, message, null, null, null)

internal fun mediaFailure(code: String, message: String) = Result.Failure(listOf(mediaDiagnostic(code, message)))
