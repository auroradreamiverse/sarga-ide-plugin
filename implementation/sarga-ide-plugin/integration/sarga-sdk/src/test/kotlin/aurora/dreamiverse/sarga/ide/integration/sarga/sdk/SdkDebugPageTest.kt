package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Path

/** Perturbs the transport boundary while keeping the real Course checkpoint records. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkDebugPageTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var events: List<ObjectNode>
    private lateinit var session: String

    @BeforeEach
    fun loadTheRecordedCourseTimeline() {
        replay = SdkRequestReplay(root, "course")
        events =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-debug-checkpoints.json"))
                .use { sdkIdeJson.readTree(it).map { record -> record as ObjectNode } }
        session = sdkIdeText(events.first(), "sessionId")
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun resumesTheRecordedCourseCheckpointsUsingTheExactCursor() {
        replay.records("debug.observe", events.take(2) + listOf(terminal(2)), 0)
        replay.records("debug.observe", listOf(events.last(), terminal(3, completed = true)), 0)
        val first = (readDebugPage(replay.requests, session, 0) as Result.Success).value
        assertEquals(listOf("configuration", "continued"), first.events.map { sdkIdeText(it, "kind") })
        assertEquals(2L, first.afterSequence)
        assertFalse(first.terminal)
        val last = (readDebugPage(replay.requests, session, first.afterSequence) as Result.Success).value
        assertEquals("exception", sdkIdeText(last.events.single().required("snapshot"), "reason"))
        assertTrue(last.terminal)
        val payload = replay.payload(1)
        assertEquals(session, sdkIdeText(payload, "sessionId"))
        assertEquals(first.afterSequence, payload.debugLong("afterSequence"))
    }

    @ParameterizedTest
    @CsvSource(
        "foreign event,Sarga returned an unrelated or out-of-order debugger checkpoint.",
        "repeated event,Sarga returned an unrelated or out-of-order debugger checkpoint.",
        "overflow,Sarga returned an unrelated or out-of-order debugger checkpoint.",
        "trailing record,Sarga returned a debugger record after the page response.",
        "unknown record,Sarga returned an unexpected debugger page record.",
        "different page,Sarga returned an inconsistent debugger page.",
        "wrong cursor,Sarga returned an inconsistent debugger page.",
        "bad terminal flag,Sarga returned an inconsistent debugger page.",
        "inlined events,Sarga returned an inconsistent debugger page.",
        "wrong exit,Sarga returned an inconsistent debugger page.",
    )
    fun refusesStreamRecordsThatDoNotBelongToTheRequestedPage(
        scenario: String,
        message: String,
    ) {
        val record = events.first()
        val end = terminal(1)
        val page = end.required("result") as ObjectNode
        val after = if (scenario == "overflow") Long.MAX_VALUE else 0L
        when (scenario) {
            "foreign event" -> record.put("sessionId", "another-session")
            "repeated event" -> record.put("sequence", 0)
            "overflow" -> record.put("sequence", Long.MIN_VALUE)
            "unknown record" -> record.put("type", "unexpected")
            "different page" -> page.put("sessionId", "another-session")
            "wrong cursor" -> page.put("afterSequence", 2)
            "bad terminal flag" -> page.put("terminal", "true")
            "inlined events" -> page.withArray("events").add(record)
        }
        val records = if (scenario == "trailing record") listOf(end, record) else listOf(record, end)
        replay.records("debug.observe", records, if (scenario == "wrong exit") 1 else 0)
        val failure = assertThrows(RuntimeException::class.java) { readDebugPage(replay.requests, session, after) }
        assertEquals(message, failure.message)
    }

    @Test
    fun rejectsANegativeCursorBeforeContactingTheSdk() {
        val failure = assertThrows(IllegalArgumentException::class.java) { readDebugPage(replay.requests, session, -1) }
        assertEquals("Select a nonnegative debugger observation cursor.", failure.message)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun retainsAnExpiredCursorDiagnosticAndRejectsAnInconsistentExitStatus() {
        val reply = sdkIdeJson.createObjectNode().put("type", "terminal").put("status", "rejected")
        reply
            .putArray("diagnostics")
            .addObject()
            .put("code", "DEBUG_CURSOR_EXPIRED")
            .put("message", "The Course checkpoints expired.")
        replay.records("debug.observe", listOf(reply), 2)
        replay.records("debug.observe", listOf(reply), 0)
        val expired = readDebugPage(replay.requests, session, 0) as Result.Failure
        assertEquals("DEBUG_CURSOR_EXPIRED", expired.diagnostics.single().code)
        val failure = assertThrows(IllegalArgumentException::class.java) { readDebugPage(replay.requests, session, 0) }
        assertEquals("Sarga returned an inconsistent debugger status.", failure.message)
    }

    @Test
    fun keepsAnIdleCursorWithoutReplayingCheckpoints() {
        replay.records("debug.observe", listOf(terminal(2)), 0)

        val page = (readDebugPage(replay.requests, session, 2) as Result.Success).value

        assertEquals(2L, page.afterSequence)
        assertFalse(page.terminal)
        assertTrue(page.events.isEmpty())
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun refusesToAdvanceTheCursorWhenTheStreamEndsBeforeThePageResponse() {
        replay.records("debug.observe", listOf(events.first()), 1)

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                readDebugPage(replay.requests, session, 0)
            }

        assertEquals("The Sarga IDE request exited with code 1 without a response.", failure.message)
    }

    @Test
    fun refusesToAdvancePastAnUnreportedCheckpoint() {
        val missingFirstEvent = events.first().put("sequence", 2)
        replay.records("debug.observe", listOf(missingFirstEvent, terminal(2)), 0)

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                readDebugPage(replay.requests, session, 0)
            }

        assertEquals("Sarga returned an unrelated or out-of-order debugger checkpoint.", failure.message)
    }

    @Test
    fun refusesToRewindToACursorFromAnEarlierPage() {
        replay.records("debug.observe", listOf(terminal(0)), 0)

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                readDebugPage(replay.requests, session, 1)
            }

        assertEquals("Sarga returned an inconsistent debugger page.", failure.message)
    }

    private fun terminal(
        after: Long,
        completed: Boolean = false,
    ): JsonNode {
        val result =
            sdkIdeJson
                .createObjectNode()
                .put("sessionId", session)
                .put("afterSequence", after)
                .put("terminal", completed)
        result.putArray("events")
        return sdkIdeJson
            .createObjectNode()
            .put("type", "terminal")
            .put("status", "ok")
            .set<JsonNode>("result", result)
    }
}
