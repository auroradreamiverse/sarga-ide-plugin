package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelineItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimelineQuery
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.URI

class SdkStoryboardTimelineTest {
    private val json = ObjectMapper()
    private val digest = "a".repeat(64)

    @Test
    fun keepsDiscoveredPinsAndDecodesACueAtTheStartOfAContinuation() {
        val pins = json.readTree("""
            {"boardId":"board","boardRevision":"board-1","timelineDigest":"$digest","profileId":"reading",
             "profileRevision":"profile-1","profileDigest":"$digest","sourceDigest":"$digest"}
        """.trimIndent())
        val selection = pins.timingSelection()
        assertEquals(pins, json.valueToTree(selection.timingFields()))
        val request = StoryboardTimelineQuery(
            ArtefactRef(URI("sarga://storyboard/board"), "sdk-storyboard", "board-1", null, null, null),
            selection,
            StoryboardTickRange(-5, 6),
            cursor = "first",
            pageRevision = "page-1",
        )
        val raw = """
            {"selection":$pins,"window":{"start":-5,"endExclusive":6},"revision":"page-1",
             "clock":{"secondsPerTick":{"numerator":"1","denominator":"24000"},"originTick":0},
             "items":[{"kind":"cue","entryId":"intro","cueId":"dialogue","trackId":"reading","tick":-3,
                       "durationTicks":4}],"nextCursor":"second"}
        """.trimIndent()
        val decoded = decodeStoryboardTimeline(request, json.readTree(raw))
        assertEquals(24_000L, decoded.clock.ticksPerSecond)
        assertEquals("second", decoded.records.next)
        val cue = assertInstanceOf(StoryboardTimelineItem.Cue::class.java, decoded.records.items.single())
        assertEquals(-3L, cue.tick)
        assertThrows(IllegalArgumentException::class.java) {
            decodeStoryboardTimeline(request, json.readTree(raw.replace("page-1", "different")))
        }
    }
}
