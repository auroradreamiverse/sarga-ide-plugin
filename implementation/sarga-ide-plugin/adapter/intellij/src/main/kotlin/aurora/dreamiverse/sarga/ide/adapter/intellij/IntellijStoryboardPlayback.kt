package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import kotlinx.coroutines.CancellationException

/** Reopens exact SDK storyboard media and presents the published clock or saved file. */
internal class IntellijStoryboardPlayback(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    private val media = IntellijMediaViews(requests, views)

    suspend fun open(
        board: StoryboardView,
        shot: StoryboardShot?,
        chooseMedia: Boolean,
    ) {
        val saved = attachments(board, shot)
        val title = shot?.title ?: board.title
        val notes = evidence(board, shot, saved)
        if (!chooseMedia && timeline(board, shot, saved, notes)) return
        val selected =
            if (saved.size > 1) {
                requests.choose("Saved Storyboard Media", saved) { it.label } ?: return
            } else {
                saved.singleOrNull()
            }
        if (selected == null) {
            static(board, shot, saved, notes, "No current playable media was published for this selection.")
            return
        }
        try {
            val base = selection(board, selected.source)
            val view = if (base.source.receiptId != null) media.savedStoryboardMedia(base) else null
            val resource =
                view?.preview?.takeIf { it.uri == view.resource }
                    ?: base.source.takeIf { it.receiptId == null }
            val file = resource?.takeIf(::isStream)?.let { media.verifiedStoryboardFile(it) }
            when {
                file != null -> {
                    val tool = media.storyboardHandoff(base)
                    val open: (suspend () -> Unit)? = tool?.let { suspend { media.openNative(base, it) } }
                    views.storyboardStream(title, file, "$notes\n${selected.label}", open)
                }

                view != null && isFrameBundle(base.source) -> {
                    val track =
                        checkNotNull(frameTrack(base, selected.evidence, view)) {
                            view.diagnostics
                                .orEmpty()
                                .firstOrNull()
                                ?.description()
                                ?: "The saved preview has no verified frame interval."
                        }
                    val tool = media.storyboardHandoff(track.selection, track.frame(track.clock.start))
                    val open: (suspend (Long) -> Unit)? =
                        if (tool == null) {
                            null
                        } else {
                            { position: Long ->
                                media.openNative(track.selection.copy(savedFrame = track.frame(position)), tool)
                            }
                        }
                    val gaps = track.clock.gaps.joinToString("\n") { "Frames ${it.first}–${it.last} unavailable" }
                    val summary = listOf(notes, selected.label, gaps).filter(String::isNotBlank).joinToString("\n")
                    views.storyboardPlayback(title, track.clock, track.clock.start, summary, handoff = open) { frame ->
                        media.savedStoryboardFrame(track, frame)
                    }
                }

                else -> {
                    static(
                        board,
                        shot,
                        saved,
                        notes,
                        view
                            ?.diagnostics
                            .orEmpty()
                            .firstOrNull()
                            ?.description()
                            ?: "Select a saved sheet or a supported media track.",
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            static(board, shot, saved, notes, failure.message ?: "The saved preview is unavailable.")
        }
    }

    private suspend fun timeline(
        board: StoryboardView,
        selected: StoryboardShot?,
        saved: List<IntellijStoryboardAttachment>,
        notes: String,
    ): Boolean {
        val timing = board.timing ?: return false
        val clock = timing.clock ?: return false
        val entries =
            board.shots
                .mapNotNull { shot ->
                    shot.resolvedRange?.let { it to shot }
                }.sortedBy { it.first.start }
        val ranges = entries.map { (range, _) -> range.start until range.endExclusive }
        val playback = IntellijPlaybackClock.timeline(clock.ticksPerSecond, ranges) ?: return false
        val markers =
            entries.map { (range, shot) ->
                IntellijPlaybackMarker("${shot.title} · ${shot.id}", range.start)
            }
        val gaps = playback.gaps.joinToString("\n") { "Timeline ticks ${it.first}–${it.last} unavailable" }
        val tracks = mutableMapOf<String, IntellijStoryboardFrameSource?>()
        var shown: Pair<Pair<String, Long>, IntellijPlaybackFrame>? = null
        val covers = mutableMapOf<String, IntellijPlaybackFrame>()
        views.storyboardPlayback(
            "${board.title} Timeline",
            playback,
            selected?.resolvedRange?.start ?: playback.start,
            listOf(notes, gaps).filter(String::isNotBlank).joinToString("\n"),
            markers,
        ) { tick ->
            val (_, shot) = entries.single { tick in it.first }
            val preview = saved.firstOrNull { it.evidence.shotId == shot.id && isFrameBundle(it.source) }
            val track =
                if (shot.id in
                    tracks
                ) {
                    tracks[shot.id]
                } else {
                    resolveTrack(board, preview).also { tracks[shot.id] = it }
                }
            if (track != null) {
                val frame = track.timelinePosition(tick, clock.originTick, clock.ticksPerSecond)
                if (frame != null && track.clock.available(frame)) {
                    val key = shot.id to frame
                    shown?.takeIf { it.first == key }?.second ?: media.savedStoryboardFrame(track, frame).also {
                        shown = key to it
                    }
                } else {
                    IntellijPlaybackFrame(null, "${shot.title} · No saved frame at tick $tick")
                }
            } else {
                covers[shot.id] ?: run {
                    val cover = shot.media.orEmpty().firstOrNull(::isImage)
                    val image = cover?.let { views.storyboardImage(it) }
                    val status = "${shot.title} · ${shot.id}" + if (image == null) " · No current preview" else ""
                    IntellijPlaybackFrame(image, status).also { covers[shot.id] = it }
                }
            }
        }
        return true
    }

    private suspend fun resolveTrack(
        board: StoryboardView,
        attachment: IntellijStoryboardAttachment?,
    ): IntellijStoryboardFrameSource? {
        if (attachment == null) return null
        val request = selection(board, attachment.source)
        return frameTrack(request, attachment.evidence, media.savedStoryboardMedia(request))
    }

    private fun frameTrack(
        base: MediaRequest,
        evidence: SavedStoryboardPreview,
        view: MediaView,
    ): IntellijStoryboardFrameSource? {
        val timebase = view.timebase ?: evidence.timebase ?: return null
        val metadata = view.metadata.orEmpty()
        if (timebase.unit != "frames" || metadata["mediaAvailability"]?.let { it != "available" } == true) return null
        val ranges = view.availableRanges.orEmpty().ifEmpty { evidence.ranges.orEmpty() }
        val clock = IntellijPlaybackClock.create(timebase, ranges) ?: return null
        val pass = metadata["pass"] ?: return null
        val profile = view.profile?.takeIf { it == evidence.profileId } ?: return null
        val settings = view.settings.orEmpty()
        return IntellijStoryboardFrameSource(
            base.copy(profile = profile, variant = pass),
            clock,
            settings["productId"],
            settings["sequenceClockOrigin"]?.toLongOrNull(),
            settings["sequenceClockRate"]?.toLongOrNull(),
        )
    }

    private suspend fun static(
        board: StoryboardView,
        shot: StoryboardShot?,
        saved: List<IntellijStoryboardAttachment>,
        notes: String,
        message: String,
    ) {
        val images = saved.map(IntellijStoryboardAttachment::source).filter(::isImage)
        val media = if (shot == null) board.shots.flatMap { it.media.orEmpty() } else shot.media.orEmpty()
        val cover = listOfNotNull(board.thumbnail.takeIf { shot == null })
        val sheets =
            (images + media.filter(::isImage) + cover).distinct().map { image ->
                val name = image.uri.path.substringAfterLast('/')
                IntellijStoryboardItem(name, IntellijEvidenceViews.describe(image), cover = image)
            }
        val root = IntellijStoryboardItem(shot?.title ?: board.title, "$message\n\n$notes", children = sheets)
        views.storyboard(shot?.title ?: board.title, root)
    }

    private fun evidence(
        board: StoryboardView,
        shot: StoryboardShot?,
        saved: List<IntellijStoryboardAttachment>,
    ): String =
        buildString {
            appendLine("${board.title} · ${board.revision}")
            shot?.let { appendLine("Shot · ${it.id}") }
            saved.forEach { appendLine(it.label) }
            val shots = if (shot == null) board.shots else listOf(shot)
            for (entry in shots) {
                entry.resolvedCues.orEmpty().forEach { appendLine("${it.trackId} · ${it.cueId} · tick ${it.tick}") }
                entry.media.orEmpty().forEach {
                    appendLine(
                        "${entry.title} · ${it.format} · ${it.receiptId ?: it.uri}",
                    )
                }
            }
            board.diagnostics.orEmpty().forEach { appendLine(it.description()) }
        }

    private fun selection(
        board: StoryboardView,
        ref: ArtefactRef,
    ): MediaRequest = MediaRequest(checkNotNull(ref.target ?: board.board.target), ref, null, null, null, null, null)

    companion object {
        private val images = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
        private val streamExtensions =
            setOf("mp4", "mov", "webm", "ogv", "mp3", "wav", "flac", "ogg", "m4a", "aac", "aiff")
        private val frameFormats =
            setOf(
                "unreal.storyboard.media",
                "sarga.rendering.frame-sequence-files",
                "sarga.blender.rendered-frame-files",
            )

        fun attachments(
            board: StoryboardView,
            shot: StoryboardShot?,
        ): List<IntellijStoryboardAttachment> {
            fun match(
                title: String,
                shotId: String?,
                saved: List<SavedStoryboardPreview>,
                refs: List<ArtefactRef>,
            ): List<IntellijStoryboardAttachment> =
                saved.mapNotNull { item ->
                    val current = item.availability == "current" && item.boardRevision == board.revision
                    if (!current || item.shotId != shotId ||
                        item.boardId != (board.sdkIdentity?.id ?: board.timing?.selection?.boardId)
                    ) {
                        return@mapNotNull null
                    }
                    val pin = item.content
                    refs
                        .firstOrNull { ref ->
                            ref.receiptId == pin.receiptId && ref.identity == pin.digest && ref.uri == pin.uri &&
                                (pin.format == null || ref.format == pin.format)
                        }?.let { IntellijStoryboardAttachment(title, it, item) }
                }
            if (shot != null) return match(shot.title, shot.id, shot.savedPreviews.orEmpty(), shot.media.orEmpty())
            return (
                match(board.title, null, board.savedPreviews.orEmpty(), board.outputs.orEmpty()) +
                    board.shots.flatMap {
                        match(it.title, it.id, it.savedPreviews.orEmpty(), it.media.orEmpty())
                    }
            ).distinct()
        }

        private fun isImage(ref: ArtefactRef) = ref.format.lowercase().removePrefix("image/") in images

        private fun isStream(ref: ArtefactRef): Boolean =
            ref.uri.path
                ?.substringAfterLast('.', "")
                ?.lowercase() in streamExtensions

        private fun isFrameBundle(ref: ArtefactRef): Boolean = ref.receiptId != null && ref.format in frameFormats
    }
}

internal data class IntellijStoryboardAttachment(
    private val title: String,
    val source: ArtefactRef,
    val evidence: SavedStoryboardPreview,
) {
    val label: String get() =
        listOf(
            title,
            source.format,
            evidence.profileId,
            source.receiptId ?: source.uri.toString(),
            evidence.actionRevision,
        ).joinToString(" · ")
}
