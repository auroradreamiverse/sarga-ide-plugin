package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderOptionsQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderOptionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

internal class IntellijMediaViews(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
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
        val options = mutableListOf<MediaRenderOption>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = requests.query<Page<MediaRenderOption>>(MediaRenderOptionsQuery(base.target, base.source, cursor = cursor),
                SargaWorkflowServer::renderOptions)
            options += page.items
            cursor = page.next
            require(cursor == null || seen.add(cursor)) { "Sarga repeated a render-option cursor." }
        } while (cursor != null)
        val eligible = options.filter { it.prerequisites.isEmpty() }
        require(eligible.isNotEmpty()) { options.flatMap { it.prerequisites }.firstOrNull()?.message
            ?: "The reviewed source has no eligible render option." }
        val option = requests.choose("Render Product and Profile", eligible) {
            "${it.productId ?: it.passId} · ${it.profileId} · ${it.planes.joinToString()}"
        } ?: return null
        val input = requests.text("Render Frame Range", "Enter the first and last frame, for example 10:20") ?: return null
        val frames = input.split(':').map { token -> token.trim().toLongOrNull() }
        val first = frames.firstOrNull()
        val last = frames.getOrNull(1)
        require(frames.size == 2 && first != null && last != null && last in first until Long.MAX_VALUE) {
            "Enter two ordered whole frame numbers."
        }
        val choice = MediaRenderOptionSelection(option.optionId, option.optionRevision, listOf(MediaRange("frames", first, last + 1)))
        val planned = requests.query<Page<MediaRenderOption>>(MediaRenderOptionsQuery(base.target, base.source, choice),
            SargaWorkflowServer::renderOptions).items.single()
        require(planned.reviewPlan != null) { "Sarga returned no exact render review." }
        return requests.review(base.target.workspace, "media.render", base.target.graphFingerprint,
            "Render ${base.source.identity}, $input, product ${planned.passId}, profile ${planned.profileId}?")?.let {
            base.copy(variant = planned.passId, firstFrame = first, lastFrame = last, profile = planned.profileId,
                renderOption = planned, grant = it)
        }
    }
}
