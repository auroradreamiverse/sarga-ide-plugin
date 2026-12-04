package aurora.dreamiverse.sarga.ide.contract.shared.contracts

data class BoardTimingSelection(
    val boardId: String,
    val boardRevision: String,
    val timelineDigest: String,
    val profileId: String,
    val profileRevision: String,
    val profileDigest: String,
    val sourceDigest: String,
)

data class StoryboardTickRange(val start: Long, val endExclusive: Long) {
    init { require(start < endExclusive) }
}

data class StoryboardTimelineQuery(
    val board: ArtefactRef,
    val selection: BoardTimingSelection,
    val window: StoryboardTickRange? = null,
    val cursor: String? = null,
    val limit: Int = 50,
    val pageRevision: String? = null,
) {
    init { require(limit in 1..100) }
}

data class StoryboardTimelineClock(val ticksPerSecond: Long, val originTick: Long) {
    init { require(ticksPerSecond > 0) }
}

sealed interface StoryboardTimelineItem {
    val entryId: String

    data class Entry(override val entryId: String, val range: StoryboardTickRange, val shotId: String?) : StoryboardTimelineItem
    data class Cue(
        override val entryId: String,
        val cueId: String,
        val trackId: String,
        val tick: Long,
        val durationTicks: Long?,
    ) : StoryboardTimelineItem {
        init { require(durationTicks == null || durationTicks > 0 && tick <= Long.MAX_VALUE - durationTicks) }
    }
}

data class StoryboardTimelinePage(
    val selection: BoardTimingSelection,
    val clock: StoryboardTimelineClock,
    val window: StoryboardTickRange?,
    val records: Page<StoryboardTimelineItem>,
)
