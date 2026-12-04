package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

class ShotPreviewFlow(
    private val boards: StoryboardPort,
    private val media: MediaPort,
) {
    /** Resolves the selected shot and opens a linked preview carrying the editorial references. */
    fun open(
        board: ArtefactRef,
        id: String,
        time: Duration,
        selected: ArtefactRef? = null,
    ): Result<MediaView> =
        when (val result = boards.shot(board, id)) {
            is Result.Failure -> result
            is Result.Success -> preview(board, result.value, time, selected)
        }

    private fun preview(
        board: ArtefactRef,
        shot: StoryboardShot,
        time: Duration,
        selected: ArtefactRef?,
    ): Result<MediaView> {
        val linked = shot.media.distinct()
        val ref = if (selected == null) linked.singleOrNull() else linked.singleOrNull { it == selected }
        val target = ref?.target
        if (ref == null || target == null || target.workspace != board.target?.workspace) {
            return creativeFailure("creative.shot-media", "Select an exact media receipt linked to this shot revision.")
        }

        val start = shot.start ?: Duration.ZERO
        val offset = time.minus(start)
        val beyondHold = shot.length?.let { !offset.isZero && offset >= it } ?: false
        return if (offset.isNegative || beyondHold) {
            outsideShot()
        } else {
            preview(board, shot, target, ref, offset)
        }
    }

    private fun preview(
        board: ArtefactRef,
        shot: StoryboardShot,
        target: TargetRef,
        ref: ArtefactRef,
        offset: Duration,
    ): Result<MediaView> {
        val saved = if (offset.isZero) savedSequence(board, shot, ref) else null
        val firstFrame = saved?.ranges?.filter { it.unit == "frames" }?.minOfOrNull { it.start }
        val preview =
            media.preview(
                MediaRequest(
                    target,
                    ref,
                    variant = null,
                    firstFrame = firstFrame,
                    lastFrame = firstFrame,
                    time = offset.takeUnless(Duration::isZero),
                    grant = null,
                    profile = saved?.profileId?.takeIf { firstFrame != null },
                ),
            )
        return when (preview) {
            is Result.Failure -> {
                preview
            }

            is Result.Success -> {
                Result.success(
                    preview.value.copy(metadata = preview.value.metadata + editorialEvidence(board, shot, ref)),
                )
            }
        }
    }

    private fun savedSequence(
        board: ArtefactRef,
        shot: StoryboardShot,
        ref: ArtefactRef,
    ): SavedStoryboardPreview? {
        val receipt = ref.receiptId
        if (receipt == null || ref.format != "unreal.storyboard.media") return null
        return shot.savedPreviews.singleOrNull { saved ->
            saved.availability == "current" && saved.boardRevision == board.identity && saved.entryId == shot.id &&
                saved.content.receiptId == receipt && saved.content.digest == ref.identity
        }
    }

    private fun editorialEvidence(
        board: ArtefactRef,
        shot: StoryboardShot,
        media: ArtefactRef,
    ): Map<String, String> =
        buildMap {
            put("board", board.uri.toASCIIString())
            put("boardRevision", board.identity)
            put("shot", shot.id)
            put("mediaRevision", media.identity)
            board.receiptId?.let { put("boardReceiptId", it) }
            media.receiptId?.let { put("mediaReceiptId", it) }
            shot.source?.let { source ->
                put("shotSource", source.uri.toASCIIString())
                source.contentDigest?.let { put("shotSourceDigest", it) }
            }
        }

    private fun outsideShot() = creativeFailure("creative.shot-time", "Choose a time within the selected shot.")
}

internal fun creativeFailure(
    code: String,
    message: String,
) = Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
