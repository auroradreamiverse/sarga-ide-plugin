package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

internal class IntellijMediaViews(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun render(
        base: MediaRequest,
        view: MediaView,
    ) {
        check("media.render" in view.capabilities.available) {
            view.capabilities.unavailable["media.render"]?.message
                ?: "The installed SDK has no reviewed render route for this media source."
        }
        val selection = reviewedMediaRange(base, view) ?: return
        val evidence = AtomicReference<RenderResult>()
        try {
            evidence.set(
                requests.run<RenderResult>(
                    "Render Sarga Media",
                    selection,
                    observe = { event -> event.snapshot?.let { evidence.set(decode<RenderResult>(it)) } },
                    send = SargaWorkflowServer::render,
                ),
            )
        } finally {
            evidence.get()?.let { output ->
                withContext(NonCancellable) {
                    val frames =
                        output.frameOutcomes
                            .joinToString { frame ->
                                "${frame.range.start}–${frame.range.endExclusive - 1} · ${frame.state}"
                            }.ifBlank { output.missingFrames.joinToString() }
                    views.show(
                        "Render Evidence",
                        IntellijEvidenceViews.describe(
                            base.source,
                            mapOf("Frame outcomes" to frames),
                            output.diagnostics,
                            output.outputs,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun reviewedMediaRange(
        base: MediaRequest,
        view: MediaView,
    ): MediaRequest? {
        val input =
            requests.text("Render Frame Range", "Enter the first and last frame, for example 10:20") ?: return null
        val frames = input.split(':').map { token -> token.trim().toLongOrNull() }
        val first = frames.firstOrNull()
        val last = frames.getOrNull(1)
        require(frames.size == 2 && first != null && last != null) { "Enter two whole frame numbers." }
        require(first >= 0 && last in first until Long.MAX_VALUE) { "Enter an ordered nonnegative frame range." }
        val pass =
            requests
                .text(
                    "Declared Render Product",
                    "Enter the render product ID from this workflow.",
                    view.metadata["pass"].orEmpty(),
                )?.trim()
                ?.takeIf(String::isNotEmpty)
        val profile =
            pass?.let {
                requests
                    .text("Declared Render Profile", "Enter the profile ID from this workflow.", view.profile.orEmpty())
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
            }
        return if (pass == null || profile == null) {
            null
        } else {
            requests
                .review(
                    base.target.workspace,
                    "media.render",
                    base.target.graphFingerprint,
                    "Render ${base.source.identity}, $input, pass $pass, profile $profile?",
                )?.let {
                    base.copy(
                        variant = pass,
                        firstFrame = first,
                        lastFrame = last,
                        profile = profile,
                        grant = it,
                    )
                }
        }
    }
}
