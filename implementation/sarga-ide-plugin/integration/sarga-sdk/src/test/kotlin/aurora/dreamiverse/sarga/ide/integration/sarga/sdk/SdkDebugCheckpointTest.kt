package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI

class SdkDebugCheckpointTest {
    @Test
    fun appliesTheRecordedPauseContinuePauseInSdkSequence() {
        val records = recorded()
        val snapshot = snapshot(records)
        val initial = snapshot.applyCheckpoint(records[0])
        val resumed = initial.applyCheckpoint(records[1])
        val paused = resumed.applyCheckpoint(records[2])
        assertEquals("paused", initial.mode)
        assertEquals(1L, initial.revision)
        assertEquals("running", resumed.mode)
        assertNull(resumed.stoppedThreadId)
        assertEquals(2L, paused.revision)
        assertEquals("exception", paused.stopReason)
        assertEquals(initial.stoppedThreadId, paused.stoppedThreadId)
        assertEquals(3L, paused.checkpoint?.sequence)
        assertEquals("native", paused.checkpoint?.boundary)
    }

    @Test
    fun keepsTheCurrentThreadLabelAndClearsFramesForTheNewStop() {
        val records = recorded()
        val firstStop = records[0].required("snapshot")
        val nextStop = records[2].required("snapshot")
        val threadId = sdkIdeText(firstStop, "stoppedThreadId")
        val thread = DebugThread(threadId, "Course game thread")
        val frame = DebugFrame(thread.id, "old-frame", "old frame", null, null, emptyList())
        val stale = snapshot(records).applyStop(firstStop).copy(threads = listOf(thread), frames = listOf(frame))
        assertEquals(stale, stale.applyStop(firstStop))
        val current = stale.applyStop(nextStop)
        assertEquals(listOf(thread), current.threads)
        assertTrue(current.frames.isEmpty())
        assertEquals(threadId, current.stoppedThreadId)
    }

    @Test
    fun rejectsCheckpointEvidenceForAnotherRunOrNativeProcess() {
        val records = recorded()
        val snapshot = snapshot(records)
        for ((key, message) in listOf(
            "runId" to "Sarga returned a checkpoint for a different run.",
            "processRef" to "Sarga returned a debugger event for another native process.",
        )) {
            val foreign = records[2].deepCopy<ObjectNode>().put(key, "another")
            val error = assertThrows(IllegalArgumentException::class.java) { snapshot.applyCheckpoint(foreign) }
            assertEquals(message, error.message)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "1.5", "\"1\"", "18446744073709551618"])
    fun refusesAnInvalidStopOrdinal(value: String) {
        val records = recorded()
        val stop = records[2].required("snapshot").deepCopy<ObjectNode>()
        stop.set<JsonNode>("stopRevision", sdkIdeJson.readTree(value))
        assertThrows(IllegalArgumentException::class.java) { snapshot(records).applyStop(stop) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["terminated", "detached"])
    fun preservesTheTerminalStateWhenASavedConfigurationArrivesAfterExit(kind: String) {
        val records = recorded()
        val resumed = snapshot(records).applyCheckpoint(records[0]).applyCheckpoint(records[1])
        val record = records[2].deepCopy<ObjectNode>().put("kind", kind).put("exitCode", 0)
        record.remove("snapshot")
        val exited = resumed.applyCheckpoint(record)
        assertEquals("terminated", exited.mode)
        assertEquals(0, exited.exitCode)
        assertNull(exited.stoppedThreadId)
        val delayed = exited.applyCheckpoint(records[0])
        assertEquals("terminated", delayed.mode)
        assertEquals(exited.revision, delayed.revision)
        assertNull(delayed.stoppedThreadId)
        assertEquals(exited.exitCode, delayed.exitCode)
        assertEquals(exited.checkpoint, delayed.checkpoint)
        assertEquals(exited.diagnostics, delayed.diagnostics)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun recordsAnExecutionConfigurationThatHasNoInitialStop(explicitNull: Boolean) {
        val records = recorded()
        val configuration = records.first().deepCopy<ObjectNode>()
        if (explicitNull) configuration.putNull("snapshot") else configuration.remove("snapshot")

        val configured = snapshot(records).applyCheckpoint(configuration)

        assertEquals("running", configured.mode)
        assertEquals(0L, configured.revision)
        assertNull(configured.stoppedThreadId)
        assertEquals("configuration", configured.checkpoint?.kind)
        assertEquals(1L, configured.checkpoint?.sequence)
    }

    @Test
    fun keepsNativeSourceEvidenceWithoutInventingANewStop() {
        val records = recorded()
        val reply =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-debug.json"))
                .use { sdkIdeJson.readTree(it) }
        val frame = reply.required("stack").items("frames").first()
        val source = frame.required("source")
        val event = records.last().deepCopy<ObjectNode>().put("kind", "checkpoint")
        event.remove("snapshot")
        event.putArray("sourceMap").add(source)
        val paused = snapshot(records).applyCheckpoint(records.first())

        val checkpoint = paused.applyCheckpoint(event)

        assertEquals("paused", checkpoint.mode)
        assertEquals(paused.revision, checkpoint.revision)
        assertEquals(paused.stoppedThreadId, checkpoint.stoppedThreadId)
        val evidence = checkNotNull(checkpoint.checkpoint).sources.single()
        assertEquals(sdkIdeText(source, "unitId"), evidence.unitId)
        assertEquals(sdkIdeText(source, "nativeInputId"), evidence.nativeInputId)
        assertEquals(sdkIdeText(source.required("authored"), "file"), evidence.authoredFile)
    }

    @Test
    fun refusesEvidenceThatIsNotAListOfMappings() {
        val records = recorded()
        val event = records.last().deepCopy<ObjectNode>()
        event.putObject("sourceMap").put("file", "Course.sarga")
        assertThrows(IllegalArgumentException::class.java) { snapshot(records).applyCheckpoint(event) }
    }

    @Test
    fun rejectsAnUnknownSdkCheckpointKindWithoutCreatingANativeStop() {
        val records = recorded()
        val terminal = records.last().deepCopy<ObjectNode>().put("kind", "vendor-specific")
        val paused = snapshot(records).applyCheckpoint(records.first())

        val rejected = assertThrows(IllegalStateException::class.java) { paused.applyCheckpoint(terminal) }

        assertEquals("Sarga returned an unknown debugger event kind.", rejected.message)
        assertEquals("paused", paused.mode)
        assertEquals(records.first().required("sequence").longValue(), paused.checkpoint?.sequence)
    }

    @Test
    fun keepsAnAlreadyTerminatedSessionClosedWhenTheFirstPersistedCheckpointArrivesLate() {
        val records = recorded()
        val terminated = snapshot(records).copy(mode = "terminated")
        val delayed = terminated.applyCheckpoint(records.first())

        assertEquals("terminated", delayed.mode)
        assertEquals(terminated.revision, delayed.revision)
        assertNull(delayed.stoppedThreadId)
        assertEquals("configuration", delayed.checkpoint?.kind)
        assertEquals(records.first().required("sequence").longValue(), delayed.checkpoint?.sequence)
    }

    private fun recorded(): List<JsonNode> =
        checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-debug-checkpoints.json"))
            .use { sdkIdeJson.readTree(it).toList() }

    private fun snapshot(records: List<JsonNode>): DebugSnapshot {
        val event = records.last()
        val build =
            ArtefactRef(URI("file:///course/Course.uproject"), "sarga.artifact.uri", "course-build", null, null, null)
        val run =
            RunRef(
                "course",
                build,
                "desktop-standalone",
                "game",
                sdkIdeText(event, "processRef"),
                nativeRunId = sdkIdeText(event, "runId"),
                nativeBinding = SdkRuntimeBinding("course-build", "desktop-standalone", "game", "/Game/Course"),
            )
        return DebugSnapshot(
            run,
            "running",
            0,
            CapabilitySet(emptySet(), emptyMap(), "course-sdk"),
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            sdkIdeText(event, "sessionId"),
        )
    }
}
