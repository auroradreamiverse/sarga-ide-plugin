package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.concurrent.atomic.AtomicReference

internal class IntellijMediaViews(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun preview(base: MediaRequest) {
        val view = requests.query<MediaView>(base, SargaWorkflowServer::preview)
        if (base.source.format in frameBundles) {
            val frame = chooseSavedFrame(view) ?: return
            views.media(
                "Sarga Media",
                requests.query<MediaView>(base.copy(savedFrame = frame), SargaWorkflowServer::preview),
            )
        } else {
            views.media("Sarga Media", view)
        }
    }

    suspend fun openNative(base: MediaRequest) {
        val source = base.source
        val frame =
            if (source.format in frameBundles) {
                chooseSavedFrame(requests.query<MediaView>(base, SargaWorkflowServer::preview)) ?: return
            } else {
                null
            }
        val plan =
            requests.query<MediaHandoffPlan>(
                MediaHandoffSelection(source, frame),
                SargaWorkflowServer::mediaHandoff,
            )
        val tool = plan.tools.singleOrNull()
        check(tool != null && plan.review != null && plan.prerequisites.isEmpty()) {
            plan.prerequisites.firstOrNull()?.message ?: "Sarga has no qualified native application for this selection."
        }
        val frameDetail = frame?.let { ", frame ordinal ${it.ordinal} from ${it.product ?: it.pass}" }.orEmpty()
        val grant =
            requests.review(
                base.target.workspace,
                "media.open-native",
                base.target.graphFingerprint,
                "Open ${source.uri}$frameDetail as ${plan.format} in ${tool.id} (${tool.profile})?",
            ) ?: return
        val snapshot = requests.query<URI>(ReviewedMediaHandoff(plan, grant), SargaWorkflowServer::openMedia)
        views.show("Native Media", "${tool.id}\n$snapshot")
    }

    private suspend fun chooseSavedFrame(view: MediaView): SavedMediaFrame? {
        val pass =
            view.metadata["pass"] ?: requests.text("Saved Render Product", "Enter the declared product ID.")
                ?: return null
        val profile =
            checkNotNull(view.profile ?: view.metadata["profileId"]) {
                "Sarga did not report the saved render profile."
            }
        val input = requests.text("Saved Frame", "Enter the frame ordinal within $pass.", "0")
        return input?.let {
            val ordinal =
                requireNotNull(it.trim().toLongOrNull()?.takeIf { index -> index >= 0 }) {
                    "Enter a nonnegative frame ordinal."
                }
            SavedMediaFrame(pass, profile, ordinal, view.settings["productId"] ?: pass)
        }
    }

    suspend fun render(base: MediaRequest) {
        val selection = reviewedMediaRange(base) ?: return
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

    private suspend fun reviewedMediaRange(base: MediaRequest): MediaRequest? {
        val selected = chooseRenderRange(base) ?: return null
        val reviewed = requests.query<List<MediaRenderChoice>>(selected, SargaWorkflowServer::renderOptions).single()
        val grant =
            requests.review(
                base.target.workspace,
                "media.render",
                base.target.graphFingerprint,
                "Render ${base.source.identity} from ${selected.firstFrame} through ${selected.lastFrame}, " +
                    "product ${reviewed.product ?: reviewed.pass}, profile ${reviewed.profile}?",
            )
        return grant?.let {
            selected.copy(variant = reviewed.pass, profile = reviewed.profile, renderChoice = reviewed, grant = it)
        }
    }

    private suspend fun chooseRenderRange(base: MediaRequest): MediaRequest? {
        val options = requests.query<List<MediaRenderChoice>>(base, SargaWorkflowServer::renderOptions)
        val available = options.filter { it.prerequisites.isEmpty() && it.ranges.isNotEmpty() }
        check(available.isNotEmpty()) {
            options.firstNotNullOfOrNull { it.prerequisites.firstOrNull()?.message }
                ?: "The selected source has no declared render products."
        }
        val choice =
            requests.choose("Sarga Render Product and Profile", available) {
                "${it.product ?: it.pass} · ${it.profile} · ${it.planes.joinToString()}"
            } ?: return null
        val intervals = choice.ranges.joinToString { "${it.start}:${it.endExclusive - 1}" }
        val input =
            requests.text(
                "Render Frame Range",
                "Choose an interval within $intervals",
                intervals.substringBefore(','),
            )
        return input?.let { parseSelectedRange(base, choice, it) }
    }

    private fun parseSelectedRange(
        base: MediaRequest,
        choice: MediaRenderChoice,
        input: String,
    ): MediaRequest {
        val frames = input.split(':').map { token -> token.trim().toLongOrNull() }
        val first = frames.firstOrNull()
        val last = frames.getOrNull(1)
        require(frames.size == 2 && first != null && last != null) { "Enter two whole frame numbers." }
        require(first <= last && choice.ranges.any { it.start <= first && it.endExclusive > last }) {
            "Enter a frame interval within the selected render product's ranges."
        }
        return base.copy(firstFrame = first, lastFrame = last, renderChoice = choice)
    }

    private companion object {
        val frameBundles =
            setOf(
                "unreal.storyboard.media",
                "sarga.rendering.frame-sequence-files",
                "sarga.blender.rendered-frame-files",
            )
    }
}
