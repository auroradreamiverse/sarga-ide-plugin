package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCuePosition
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkStoryboardTimelineReviewTest {
    @TempDir
    lateinit var root: Path

    private lateinit var wire: SdkRequestReplay
    private lateinit var storyboards: SdkStoryboards
    private lateinit var page: ObjectNode
    private lateinit var board: ArtefactRef
    private lateinit var timing: List<ObjectNode>

    @BeforeEach
    fun loadTheAuthoredHarbourBoardAndRealPagedTiming() {
        wire = SdkRequestReplay(root, "main")
        wire.announceSession("recorded-harbour-timeline")
        val project = wire.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":main"}]}""")
        storyboards = SdkStoryboards(wire.channel)
        page = sdkPipelineFixture("harbour-storyboard.json") as ObjectNode
        val header = page.items("items").first()
        val authored = project.resolve(sdkIdeText(header.required("source"), "path"))
        Files.createDirectories(authored.parent)
        checkNotNull(javaClass.getResourceAsStream("/sdk-pipeline-replies/harbour-production.sarga"))
            .use { Files.copy(it, authored) }
        board = SdkStoryboardRecords(wire.scope, wire.target).board(header).board
        timing = storyboardRecords("harbour-timeline-pages.json")
    }

    @AfterEach
    fun closeWorkspaceBinding() = wire.close()

    @Test
    fun resolvesEveryHarbourShotAndKeepsTheVoiceCueAtItsRecordedTick() {
        val view = openTimeline()
        val resolved = checkNotNull(view.timing)
        assertEquals(4L, resolved.clock?.ticksPerSecond)
        assertEquals("review-playback", resolved.selection.profileId)
        assertEquals(listOf("arrival", "reaction", "return"), view.shots.map { it.id })
        assertEquals(listOf(40L, 44L, 48L), view.shots.map { it.resolvedRange?.start })
        assertEquals(listOf(10L, 11L, 12L), view.shots.map { it.start?.seconds })
        assertEquals(List(3) { Duration.ofSeconds(1) }, view.shots.map { it.length })
        assertEquals(StoryboardTickRange(44, 48), view.shots[1].resolvedRange)
        assertEquals(listOf(StoryboardCuePosition("voice", "reading", 45, 4)), view.shots[1].resolvedCues)
        assertEquals(timing.first().required("selection"), wire.payload(1).required("selection"))
        assertFalse(wire.payload(1).has("cursor"))
        assertEquals(sdkIdeText(timing.first(), "nextCursor"), sdkIdeText(wire.payload(2), "cursor"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "selection",
            "scale",
            "zero rate",
            "clock changed",
            "revision changed",
            "cursor type",
            "cursor repeated",
            "range",
            "duplicate interval",
            "cue tick",
            "unknown item",
        ],
    )
    fun refusesANonmatchingClockOrTimelineRatherThanShowingPartialTiming(dimension: String) {
        val first = timing.first()
        val next = timing.last()
        val clock = first.required("clock") as ObjectNode
        val cue = next.items("items").first() as ObjectNode
        val range = first.items("items").first().required("range") as ObjectNode
        when (dimension) {
            "selection" -> (next.required("selection") as ObjectNode).put("profileId", "other-profile")
            "scale" -> (clock.required("secondsPerTick") as ObjectNode).put("numerator", "2")
            "zero rate" -> (clock.required("secondsPerTick") as ObjectNode).put("denominator", "0")
            "clock changed" -> (next.required("clock") as ObjectNode).put("originTick", 4)
            "revision changed" -> next.put("revision", "other-revision")
            "cursor type" -> first.put("nextCursor", 4)
            "cursor repeated" -> next.put("nextCursor", sdkIdeText(first, "nextCursor"))
            "range" -> range.put("endExclusive", 39)
            "duplicate interval" -> next.withArray("items").add(first.items("items").first())
            "cue tick" -> cue.put("tick", "45")
            else -> cue.put("kind", "unexpected")
        }
        queueTimeline()
        val result = storyboards.openBoard(board) as Result.Failure
        assertEquals("sdk.storyboard", result.diagnostics.single().code)
    }

    @Test
    fun retainsAuthoredTimingAndTheNativeDiagnosticWhenTheTimelineIsUnavailable() {
        wire.respond("storyboards.query", page)
        wire.fail("storyboards.timeline.resolve", "STORYBOARD_TIMELINE_UNAVAILABLE")
        val view = (storyboards.openBoard(board) as Result.Success).value
        assertEquals(listOf("arrival", "reaction", "return"), view.shots.map { it.id })
        assertEquals(Duration.ofSeconds(10), view.shots.first().start)
        assertNull(view.timing?.clock)
        assertEquals(1, view.diagnostics.count { it.code == "STORYBOARD_TIMELINE_UNAVAILABLE" })
    }

    @Test
    fun doesNotInventADurationWhenASavedCueOmitsIt() {
        val cue = timing.last().items("items").first() as ObjectNode
        cue.putNull("durationTicks")
        val read = openTimeline().shots[1].resolvedCues.single()
        assertEquals("voice", read.cueId)
        assertEquals(45L, read.tick)
        assertNull(read.durationTicks)
    }

    @Test
    fun keepsTheResolvedVoiceCueWhenTheSdkHasNoResolvedRangeForItsPanel() {
        val continuation = timing.first()
        val rows =
            continuation.items("items").filter {
                sdkIdeText(it, "entryId") != "reaction" || sdkIdeText(it, "kind") == "cue"
            }
        continuation.putArray("items").addAll(rows)

        val view = openTimeline()
        val reaction = view.shots.single { it.id == "reaction" }

        assertNull(reaction.resolvedRange)
        assertNull(reaction.length)
        assertEquals(45L, reaction.resolvedCues.single().tick)
        assertEquals(
            40L,
            view.shots
                .single { it.id == "arrival" }
                .resolvedRange
                ?.start,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["1.5", "\"40\"", "18446744073709551616"])
    fun refusesTickPositionsOutsideAnExactLongOnTheSavedHarbourTimeline(tick: String) {
        val range =
            timing
                .first()
                .items("items")
                .first()
                .required("range") as ObjectNode
        range.replace("start", sdkIdeJson.readTree(tick))
        queueTimeline()

        val result = storyboards.openBoard(board) as Result.Failure

        assertEquals("sdk.storyboard", result.diagnostics.single().code)
        assertEquals("Sarga returned an invalid storyboard start.", result.diagnostics.single().message)
    }

    private fun queueTimeline() {
        wire.respond("storyboards.query", page)
        timing.forEach { wire.respond("storyboards.timeline.resolve", it) }
    }

    private fun openTimeline(): StoryboardView {
        queueTimeline()
        return (storyboards.openBoard(board) as Result.Success).value
    }
}
