package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPort

class ShotPreviewFlow(
    private val boards: StoryboardPort,
    private val media: MediaPort,
) {
    fun open(board: ArtefactRef, id: String, time: Duration, selected: ArtefactRef? = null): Result<MediaView> {
        val result = boards.shot(board, id)
        if (result is Result.Failure) return result
        val shot = (result as Result.Success).value
        val linked = shot.media.distinct()
        val ref = if (selected == null) linked.singleOrNull() else linked.singleOrNull { it == selected }
        val target = ref?.target
        if (ref == null || target == null || target.workspace != board.target?.workspace) {
            return creativeFailure("creative.shot-media", "Select an exact media receipt linked to this shot revision.")
        }

        val start = shot.start ?: Duration.ZERO
        if (time < start) return outsideShot()
        val offset = time.minus(start)
        val length = shot.length
        if (length != null && !offset.isZero && offset >= length) return outsideShot()

        return media.preview(MediaRequest(
            target, ref, variant = null, firstFrame = null, lastFrame = null,
            time = offset.takeUnless(Duration::isZero), grant = null,
        ))
    }

    private fun outsideShot() = creativeFailure("creative.shot-time", "Choose a time within the selected shot.")
}

internal fun creativeFailure(code: String, message: String) =
    Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
