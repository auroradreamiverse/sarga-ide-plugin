package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.floor

internal class IntellijMediaViews(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun savedStoryboardMedia(base: MediaRequest): MediaView =
        requests.query<MediaView>(base, SargaWorkflowServer::preview).also {
            check(it.source == base.source) { "Sarga returned a different storyboard media receipt." }
        }

    suspend fun savedStoryboardFrame(
        track: IntellijStoryboardFrameSource,
        position: Long,
    ): IntellijPlaybackFrame {
        check(track.clock.available(position)) { "Frame $position is outside the saved intervals." }
        val source = track.selection.source
        val request =
            if (source.format == "unreal.storyboard.media") {
                track.selection.copy(firstFrame = position, lastFrame = position)
            } else {
                track.selection.copy(savedFrame = track.frame(position))
            }
        val view = savedStoryboardMedia(request)
        val image =
            checkNotNull(view.preview?.takeIf { it.uri == view.resource }) {
                view.diagnostics
                    .orEmpty()
                    .firstOrNull()
                    ?.description() ?: "Frame $position has no saved image."
            }
        withContext(Dispatchers.IO) {
            val bundle = checkNotNull(localPath(source.uri)).toRealPath()
            val member = checkNotNull(localPath(image.uri)).toRealPath()
            check(Files.isDirectory(bundle) && member != bundle && member.startsWith(bundle)) {
                "The saved frame is outside its verified bundle."
            }
        }
        val verified =
            checkNotNull(views.storyboardImage(image, thumbnail = false)) {
                "Frame $position failed its saved image digest check."
            }
        return IntellijPlaybackFrame(verified, "Frame $position · ${image.identity}")
    }

    suspend fun storyboardHandoff(
        base: MediaRequest,
        frame: SavedMediaFrame? = null,
    ): MediaHandoffTool? {
        val selected = MediaHandoffSelection(base.source, frame)
        return try {
            val plan = requests.query<MediaHandoffPlan>(selected, SargaWorkflowServer::mediaHandoff)
            plan.tools.singleOrNull()?.takeIf {
                plan.selection == selected && plan.review != null && plan.prerequisites.isEmpty()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalStateException) {
            null
        }
    }

    suspend fun verifiedStoryboardFile(ref: ArtefactRef): Path? =
        withContext(Dispatchers.IO) {
            val file = localPath(ref.uri) ?: return@withContext null
            file.takeIf { Files.isRegularFile(it) && storyboardFileDigest(it) == ref.identity }
        }

    private fun localPath(uri: URI): Path? =
        uri.takeIf { it.scheme == "file" && it.authority == null && it.query == null && it.fragment == null }?.let(
            Path::of,
        )

    suspend fun preview(base: MediaRequest) {
        val view = requests.query<MediaView>(base, SargaWorkflowServer::preview)
        if (base.savedFrame == null && base.source.format in frameBundles) {
            val frame = chooseSavedFrame(view) ?: return
            views.media(
                "Sarga Media",
                requests.query<MediaView>(base.copy(savedFrame = frame), SargaWorkflowServer::preview),
            )
        } else {
            views.media("Sarga Media", view)
        }
    }

    suspend fun openNative(
        base: MediaRequest,
        expectedTool: MediaHandoffTool? = null,
    ) {
        val source = base.source
        val frame =
            if (base.savedFrame != null) {
                base.savedFrame
            } else if (source.format in frameBundles) {
                chooseSavedFrame(requests.query<MediaView>(base, SargaWorkflowServer::preview)) ?: return
            } else {
                null
            }
        val selection = MediaHandoffSelection(source, frame)
        val plan =
            requests.query<MediaHandoffPlan>(
                selection,
                SargaWorkflowServer::mediaHandoff,
            )
        val tool = plan.tools.singleOrNull()
        check(tool != null && plan.review != null && plan.prerequisites.isEmpty()) {
            plan.prerequisites.firstOrNull()?.message ?: "Sarga has no qualified native application for this selection."
        }
        check(plan.selection == selection && (expectedTool == null || tool == expectedTool)) {
            "The reviewed native media selection changed. Open the saved result again."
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
        val evidence = IntellijRenderEvidence()
        try {
            evidence.record(
                requests.run<RenderResult>(
                    "Render Sarga Media",
                    selection,
                    observe = evidence::progress,
                    send = SargaWorkflowServer::render,
                ),
            )
            evidence.finish(OperationPhase.COMPLETED)
        } catch (cancelled: CancellationException) {
            evidence.finish(OperationPhase.CANCELLED)
            throw cancelled
        } catch (failure: Exception) {
            evidence.finish(OperationPhase.FAILED)
            throw failure
        } finally {
            val result = evidence.snapshot(base.source)
            withContext(NonCancellable) { views.renderEvidence(result) }
        }
    }

    private suspend fun reviewedMediaRange(base: MediaRequest): MediaRequest? {
        val selected = chooseRenderRange(base) ?: return null
        val reviewed = requests.query<List<MediaRenderChoice>>(selected, SargaWorkflowServer::renderOptions).single()
        return approveRenderRange(selected, reviewed)
    }

    /** Applies native review to an already selected interval before allowing execution. */
    suspend fun approveRenderRange(
        selected: MediaRequest,
        reviewed: MediaRenderChoice,
    ): MediaRequest? {
        val offered = checkNotNull(selected.renderChoice)
        check(
            reviewed.review != null && reviewed.copy(review = null) == offered.copy(review = null),
        ) { "Sarga returned a different render selection. Review the current product and frame range." }
        val grant =
            requests.review(
                selected.target.workspace,
                "media.render",
                selected.target.graphFingerprint,
                "Render ${selected.source.identity} from ${selected.firstFrame} through ${selected.lastFrame}, " +
                    "product ${reviewed.product ?: reviewed.pass}, profile ${reviewed.profile}?",
            )
        return grant?.let {
            selected.copy(variant = reviewed.pass, profile = reviewed.profile, renderChoice = reviewed, grant = it)
        }
    }

    private suspend fun chooseRenderRange(base: MediaRequest): MediaRequest? {
        val discovery = base.copy(firstFrame = null, lastFrame = null, renderChoice = null, grant = null)
        val options = requests.query<List<MediaRenderChoice>>(discovery, SargaWorkflowServer::renderOptions)
        return selectRenderRange(base, options)
    }

    /** Filters the SDK's published products and collects one interval without starting a render. */
    suspend fun selectRenderRange(
        base: MediaRequest,
        options: List<MediaRenderChoice>,
    ): MediaRequest? {
        val pinned = base.renderChoice
        val available =
            options.filter {
                it.prerequisites.isEmpty() && it.ranges.isNotEmpty() &&
                    (pinned == null || it.copy(review = null) == pinned.copy(review = null))
            }
        check(available.isNotEmpty()) {
            options.firstNotNullOfOrNull { it.prerequisites.firstOrNull()?.message }
                ?: "The selected source has no declared render products."
        }
        val choice =
            if (pinned != null) {
                available.single()
            } else {
                requests.choose("Sarga Render Product and Profile", available) {
                    "${it.product ?: it.pass} · ${it.profile} · ${it.planes.joinToString()}"
                } ?: return null
            }
        val intervals = choice.ranges.joinToString { "${it.start}:${it.endExclusive - 1}" }
        val input =
            if (base.firstFrame != null && base.lastFrame != null) {
                "${base.firstFrame}:${base.lastFrame}"
            } else {
                requests.text(
                    "Render Frame Range",
                    "Choose an interval within $intervals",
                    intervals.substringBefore(','),
                )
            }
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

internal data class IntellijStoryboardFrameSource(
    val selection: MediaRequest,
    val clock: IntellijPlaybackClock,
    val product: String?,
    private val sequenceOrigin: Long?,
    private val sequenceRate: Long?,
) {
    fun frame(position: Long): SavedMediaFrame =
        SavedMediaFrame(
            checkNotNull(selection.variant),
            checkNotNull(selection.profile),
            position - clock.start,
            product,
        )

    fun timelinePosition(
        tick: Long,
        origin: Long,
        rate: Long,
    ): Long? =
        if (sequenceOrigin == origin && sequenceRate == rate && rate > 0) {
            floor((tick.toDouble() - origin) / rate / clock.secondsPerUnit).toLong()
        } else {
            null
        }
}
