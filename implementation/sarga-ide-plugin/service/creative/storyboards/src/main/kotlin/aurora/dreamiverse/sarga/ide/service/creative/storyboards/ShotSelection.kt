package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView

internal class ShotSelection {
    fun select(
        board: StoryboardView,
        id: String,
    ): Result<StoryboardShot> =
        board.shots.singleOrNull { it.id == id }?.let { Result.success(it) }
            ?: storyboardFailure("storyboard.shot", "Choose an entry in the selected storyboard revision.")

    fun atTime(
        board: StoryboardView,
        time: Duration,
    ): Result<StoryboardShot> {
        if (time.isNegative) return storyboardFailure("storyboard.time", "Choose a non-negative timeline position.")
        val clock = board.timing?.clock
        val matches =
            when {
                clock != null -> matchingTicks(board, clock, time)
                board.timing == null -> matchingDurations(board, time)
                else -> emptyList()
            }
        return when {
            matches.size == 1 -> {
                Result.success(matches.single())
            }

            matches.isNotEmpty() -> {
                storyboardFailure("storyboard.time-ambiguous", "Choose a shot from the overlapping timeline entries.")
            }

            board.shots.none {
                if (clock ==
                    null
                ) {
                    it.start != null && it.length != null
                } else {
                    it.resolvedRange != null
                }
            } -> {
                storyboardFailure(
                    "storyboard.timeline-unavailable",
                    "This storyboard revision has no resolved timeline.",
                )
            }

            else -> {
                storyboardFailure("storyboard.time", "No shot occupies this position in the selected timeline.")
            }
        }
    }

    private fun hasTimeline(
        board: StoryboardView,
        clock: StoryboardClock?,
    ): Boolean =
        when {
            clock != null -> board.shots.any { it.resolvedRange != null }
            board.timing == null -> board.shots.any { it.start != null && it.length != null }
            else -> false
        }

    private fun matchingDurations(
        board: StoryboardView,
        time: Duration,
    ): List<StoryboardShot> =
        board.shots.filter { shot ->
            val start = shot.start
            val length = shot.length
            start != null && length != null && time >= start && time.minus(start) < length
        }

    private fun matchingTicks(
        board: StoryboardView,
        clock: StoryboardClock,
        time: Duration,
    ): List<StoryboardShot> {
        val rate = clock.ticksPerSecond.toBigInteger()
        val seconds = time.seconds.toBigInteger() * rate
        val subsecond = time.nano.toBigInteger() * rate / NANOS_PER_SECOND.toBigInteger()
        val tick = runCatching { (clock.originTick.toBigInteger() + seconds + subsecond).longValueExact() }.getOrNull()
        return board.shots.filter { shot -> tick != null && shot.resolvedRange?.contains(tick) == true }
    }
}

private const val NANOS_PER_SECOND = 1_000_000_000L
