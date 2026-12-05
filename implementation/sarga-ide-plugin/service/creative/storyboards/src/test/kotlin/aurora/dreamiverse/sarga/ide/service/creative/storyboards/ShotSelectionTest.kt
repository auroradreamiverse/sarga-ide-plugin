package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTiming
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration

class ShotSelectionTest {
    private val selector = ShotSelection()
    private val board = ArtefactRef(URI("file:///project/storyboards/review/document.json"), "storyboard-json", "review-digest", null, null, null)

    @Test
    fun `selects the next entry on the boundary of two consecutive shots`() {
        val hero = shot("hero", 0, 0)
        val profile = shot("profile", 1, 2000)
        val view = StoryboardView(board, "Product review", board.identity, listOf(hero, profile), emptyList())
        assertEquals(Result.Success(hero), selector.atTime(view, Duration.ofMillis(1999)))
        assertEquals(Result.Success(profile), selector.atTime(view, Duration.ofMillis(2000)))
        val end = selector.atTime(view, Duration.ofMillis(4000)) as Result.Failure
        assertEquals("storyboard.time", end.diagnostics.single().code)
    }

    @Test
    fun `reports overlapping shots and unavailable time on a static board`() {
        val hero = shot("hero", 0, 0)
        val profile = shot("profile", 1, 1000)
        val view = StoryboardView(board, "Product review", board.identity, listOf(hero, profile), emptyList())
        assertEquals("storyboard.time-ambiguous",
            (selector.atTime(view, Duration.ofMillis(1000)) as Result.Failure).diagnostics.single().code)
        val static = hero.copy(start = null)
        val saved = view.copy(shots = listOf(static, profile.copy(length = null)))
        assertEquals(Result.Success(static), selector.select(saved, static.id))
        assertEquals("storyboard.timeline-unavailable",
            (selector.atTime(saved, Duration.ZERO) as Result.Failure).diagnostics.single().code)
    }

    @Test
    fun refusesUnknownEntriesAndPositionsBeforeTheReviewTimeline() {
        val hero = shot("hero", 0, 1000)
        val view = StoryboardView(board, "Product review", board.identity, listOf(hero), emptyList())
        val unknown = selector.select(view, "deleted-entry") as Result.Failure
        assertEquals("storyboard.shot", unknown.diagnostics.single().code)
        val invalid = selector.atTime(view, Duration.ofMillis(-1)) as Result.Failure
        assertEquals("storyboard.time", invalid.diagnostics.single().code)
        val gap = selector.atTime(view, Duration.ZERO) as Result.Failure
        assertEquals("storyboard.time", gap.diagnostics.single().code)
    }

    @Test
    fun usesTheExactClockForAStoryboardBoundaryBetweenNanoseconds() {
        val firstTick = HARBOUR_CLOCK_ORIGIN
        val secondTick = firstTick + 1
        val endTick = firstTick + HARBOUR_TICKS_PER_SECOND
        val arrival = shot("arrival", 0, 0).copy(resolvedRange = StoryboardTickRange(firstTick, secondTick))
        val exchange = shot("exchange", 1, 0).copy(resolvedRange = StoryboardTickRange(secondTick, endTick))
        val pin =
            StoryboardTimingSelection("harbour", board.identity, "timeline", "review", "v1", "profile", "authored")
        val clock = StoryboardClock(HARBOUR_TICKS_PER_SECOND, HARBOUR_CLOCK_ORIGIN)
        val timing = StoryboardTiming(pin, clock, "harbour-timed")
        val view =
            StoryboardView(
                board,
                "Harbour review",
                board.identity,
                listOf(arrival, exchange),
                emptyList(),
                timing = timing,
            )

        assertEquals(Result.Success(arrival), selector.atTime(view, Duration.ofNanos(NANOSECOND_BEFORE_EXCHANGE)))
        assertEquals(Result.Success(exchange), selector.atTime(view, Duration.ofNanos(NANOSECOND_BEFORE_EXCHANGE + 1)))
        val end = selector.atTime(view, Duration.ofSeconds(1)) as Result.Failure
        assertEquals("storyboard.time", end.diagnostics.single().code)
    }

    @Test
    fun distinguishesAnUnavailableSdkTimelineFromAnOutOfRangePosition() {
        val arrival = shot("arrival", 0, 0)
        val pin =
            StoryboardTimingSelection("harbour", board.identity, "timeline", "review", "v1", "profile", "authored")
        val pending =
            StoryboardView(
                board,
                "Harbour review",
                board.identity,
                listOf(arrival),
                emptyList(),
                timing = StoryboardTiming(pin),
            )
        expectTimeFailure("storyboard.timeline-unavailable", pending, Duration.ZERO)

        val clock = StoryboardClock(HARBOUR_TICKS_PER_SECOND, HARBOUR_CLOCK_ORIGIN)
        val unresolved = pending.copy(timing = StoryboardTiming(pin, clock, "harbour-timed"))
        expectTimeFailure("storyboard.timeline-unavailable", unresolved, Duration.ZERO)

        val resolved = arrival.copy(resolvedRange = StoryboardTickRange(HARBOUR_CLOCK_ORIGIN, HARBOUR_CLOCK_ORIGIN + 1))
        val view = unresolved.copy(shots = listOf(resolved, shot("exchange", 1, 2000)))
        assertEquals(Result.Success(resolved), selector.atTime(view, Duration.ZERO))
        expectTimeFailure("storyboard.time", view, Duration.ofSeconds(Long.MAX_VALUE))
    }

    private fun expectTimeFailure(
        code: String,
        view: StoryboardView,
        cursor: Duration,
    ) {
        val result = selector.atTime(view, cursor) as Result.Failure
        assertEquals(code, result.diagnostics.single().code)
    }

    private fun shot(id: String, position: Int, start: Long): StoryboardShot =
        StoryboardShot(id, id, position, Duration.ofMillis(start), Duration.ofSeconds(2),
            emptyList(), emptyList(), emptyList(), null)
}

private const val NANOSECOND_BEFORE_EXCHANGE = 333_333_333L
private const val HARBOUR_TICKS_PER_SECOND = 3L
private const val HARBOUR_CLOCK_ORIGIN = 30L
