package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView

internal class ShotSelection {
    fun select(board: StoryboardView, id: String): Result<StoryboardShot> =
        board.shots.singleOrNull { it.id == id }?.let { Result.success(it) }
            ?: storyboardFailure("storyboard.shot", "Choose an entry in the selected storyboard revision.")

    fun atTime(board: StoryboardView, time: Duration): Result<StoryboardShot> {
        if (time.isNegative) return storyboardFailure("storyboard.time", "Choose a non-negative timeline position.")
        val matches = board.shots.filter { shot ->
            val start = shot.start
            val length = shot.length
            start != null && length != null && time >= start && time.minus(start) < length
        }
        if (matches.size == 1) return Result.success(matches.single())
        return when {
            matches.isNotEmpty() -> storyboardFailure("storyboard.time-ambiguous", "Choose a shot from the overlapping timeline entries.")
            board.shots.none { it.start != null && it.length != null } ->
                storyboardFailure("storyboard.timeline-unavailable", "This storyboard revision has no resolved timeline.")
            else -> storyboardFailure("storyboard.time", "No shot occupies this position in the selected timeline.")
        }
    }
}
