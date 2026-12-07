package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Pins the source, board, timeline and profile for timing resolution.
 *
 * @property boardId SDK board identity.
 * @property boardRevision Exact reviewed board revision.
 * @property timelineDigest Digest of the authored timeline.
 * @property profileId Selected playback profile.
 * @property profileRevision Exact advertised revision of the profile.
 * @property profileDigest Digest of the selected profile.
 * @property sourceDigest Digest of the authored board source.
 */
data class StoryboardTimingSelection(
    val boardId: String,
    val boardRevision: String,
    val timelineDigest: String,
    val profileId: String,
    val profileRevision: String,
    val profileDigest: String,
    val sourceDigest: String,
)

/**
 * Carries the exact timing selection and any resolved clock.
 *
 * @property selection Values required by the read-only timeline request.
 * @property clock SDK production clock when resolution succeeds.
 * @property resolvedRevision SDK revision of the clock and resolved positions.
 */
data class StoryboardTiming(
    val selection: StoryboardTimingSelection,
    val clock: StoryboardClock? = null,
    val resolvedRevision: String? = null,
)

/**
 * Describes the exact production clock published by Sarga.
 *
 * @property ticksPerSecond Positive count of ticks in one second.
 * @property originTick Tick corresponding to the production time origin.
 */
data class StoryboardClock(
    val ticksPerSecond: Long,
    val originTick: Long,
) {
    init {
        require(ticksPerSecond > 0) { "A storyboard clock must have a positive rate." }
    }
}

/**
 * Identifies a nonempty half-open interval on a storyboard clock.
 *
 * @property start First tick contained by the interval.
 * @property endExclusive First tick after the interval.
 */
data class StoryboardTickRange(
    val start: Long,
    val endExclusive: Long,
) {
    init {
        require(start < endExclusive) { "A storyboard tick range must be nonempty." }
    }

    /** Tests whether the tick belongs to this interval. */
    operator fun contains(tick: Long): Boolean = tick >= start && tick < endExclusive
}

/**
 * Places an authored cue on a resolved clock.
 *
 * @property cueId Identity of the authored cue.
 * @property trackId Track containing the cue.
 * @property tick Resolved cue start.
 * @property durationTicks Duration when reported by the SDK.
 */
data class StoryboardCuePosition(
    val cueId: String,
    val trackId: String,
    val tick: Long,
    val durationTicks: Long? = null,
)

/** Source, board and authored timing revision required by the Presentation wire request. */
data class PresentationTimingSelection(
    val board: PresentationBoardRef,
    val timingRevision: String,
) {
    init {
        require(board.boardRevision != null && isPresentationDigest(timingRevision))
    }
}

data class PresentationTimelineQuery(
    val selection: PresentationTimingSelection,
    val window: StoryboardTickRange? = null,
    val cursor: String? = null,
)

/** A page of the host's resolved timeline in wire order. */
data class PresentationTimeline(
    val selection: PresentationTimingSelection,
    val timelineDigest: String,
    val clock: StoryboardClock,
    val range: StoryboardTickRange,
    val window: StoryboardTickRange?,
    val items: Page<PresentationTimelineItem>,
) {
    init {
        require(isPresentationDigest(timelineDigest))
    }
}

sealed interface PresentationTimelineItem {
    val entryId: String

    data class Entry(override val entryId: String, val range: StoryboardTickRange) : PresentationTimelineItem

    data class Cue(
        override val entryId: String,
        val position: StoryboardCuePosition,
        val sourceStartTick: Long?,
    ) : PresentationTimelineItem
}
