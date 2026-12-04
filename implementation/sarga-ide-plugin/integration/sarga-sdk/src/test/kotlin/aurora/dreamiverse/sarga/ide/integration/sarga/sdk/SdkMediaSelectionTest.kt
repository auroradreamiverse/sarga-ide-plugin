package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI

class SdkMediaSelectionTest {
    @Test
    fun preservesTheArrivalCutsceneClockAndHalfOpenRange() {
        val evidence = arrival()
        val clock = mediaTimebase(evidence.required("timebase"))
        val range = mediaRange(evidence.items("availableRanges").single())
        assertEquals("frames", clock.unit)
        assertEquals(1L, clock.numerator)
        assertEquals(24L, clock.denominator)
        assertEquals(MediaRange("frames", 8L, 9L), range)
        val frame = request().copy(firstFrame = 8, lastFrame = 8)
        assertEquals(range, frame.frameRange())
        assertEquals(mapOf("unit" to "frames", "start" to 8L, "endExclusive" to 9L), range.payload())
        assertTrue(range.contains(checkNotNull(frame.frameRange())))
        assertFalse(range.contains(MediaRange("frames", 7, 9)))
        assertFalse(range.contains(MediaRange("frames", 8, 10)))
        assertFalse(range.contains(MediaRange("ticks", 8, 9)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["8.5", "\"8\"", "18446744073709551624", "null"])
    fun refusesFrameCoordinatesAndRatesOutsideTheExactWireInteger(value: String) {
        val evidence = arrival()
        val range = evidence.items("availableRanges").single() as ObjectNode
        val clock = evidence.required("timebase") as ObjectNode
        for (field in listOf("start", "endExclusive")) {
            val altered = range.deepCopy().set<ObjectNode>(field, sdkIdeJson.readTree(value))
            val failure = assertThrows(IllegalArgumentException::class.java) { mediaRange(altered) }
            assertEquals("Sarga returned an invalid media $field.", failure.message)
        }
        for (field in listOf("numerator", "denominator")) {
            val altered = clock.deepCopy().set<ObjectNode>(field, sdkIdeJson.readTree(value))
            val failure = assertThrows(IllegalArgumentException::class.java) { mediaTimebase(altered) }
            assertEquals("Sarga returned an invalid media $field.", failure.message)
        }
    }

    @Test
    fun distinguishesAReviewedNegativeFrameFromAnUnreviewedOrOverflowingRange() {
        val selected = request()
        val evidence = arrival()
        val clock = mediaTimebase(evidence.required("timebase"))
        val review =
            MediaRenderChoice(
                "arrival",
                "arrival-options",
                "arrival-graph",
                "arrival-input",
                "main",
                null,
                listOf("beauty"),
                "production",
                "arrival-profile",
                clock,
                listOf(MediaRange("frames", -2, 9)),
                listOf("png"),
                emptyList(),
                null,
            )
        assertNull(selected.frameRange())
        assertNull(selected.copy(firstFrame = 8).frameRange())
        assertNull(selected.copy(lastFrame = 8).frameRange())
        assertNull(selected.copy(firstFrame = 9, lastFrame = 8).frameRange())
        assertNull(selected.copy(firstFrame = 8, lastFrame = Long.MAX_VALUE).frameRange())
        assertNull(selected.copy(firstFrame = -2, lastFrame = 8).frameRange())
        assertEquals(
            MediaRange("frames", -2, 9),
            selected.copy(firstFrame = -2, lastFrame = 8, renderChoice = review).frameRange(),
        )
        assertEquals(
            MediaRange("frames", Long.MAX_VALUE - 1, Long.MAX_VALUE),
            selected
                .copy(
                    firstFrame = Long.MAX_VALUE - 1,
                    lastFrame = Long.MAX_VALUE - 1,
                ).frameRange(),
        )
    }

    private fun arrival(): JsonNode =
        checkNotNull(
            javaClass.getResourceAsStream("/sdk-batch/arrival-media-timing.json"),
        ).use { sdkIdeJson.readTree(it) }

    private fun request(): MediaRequest {
        val workspace = WorkspaceRef("arrival", URI("file:///arrival"), 1)
        val target = TargetRef(workspace, ":", "boards", "sarga", "graph", SourceDialect.KOTLIN)
        val artefact =
            ArtefactRef(URI("file:///arrival/cutscene"), "unreal.storyboard.media", "retained", target, null, null)
        return MediaRequest(target, artefact, null, null, null, null, null)
    }
}
