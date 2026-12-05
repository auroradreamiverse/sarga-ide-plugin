package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCheckpoint
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.stream.Stream

@Timeout(10)
class DebugEventStreamTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsTheAcceptedSnapshotAndReplaysTheAttachmentInOrder() {
        val (state, attachment) = binding()
        val staged = paused(attachment.request, revision = 2L)
        val connected = staged.copy(revision = 3L)
        val events =
            listOf(
                event(sequence = 1),
                event(sequence = 2, snapshot = staged),
                event(sequence = 3, terminal = Result.success(connected)),
            )
        val native = RecordedEvents(events)
        val operation = DebugOperation(native, attachment, state, DebugSourceMapper())
        assertEquals(events, operation.events().use { it.toList() })
        assertEquals(events, operation.events().use { it.toList() })
        assertEquals(connected, attachment.snapshot)
        assertEquals(Result.Success(Unit), operation.cancel())
        assertTrue(native.cancelled.get())
    }

    @Test
    fun stopsMalformedAttachmentEventsBeforeTheyCanRegisterAForeignSession() {
        val (state, attachment) = binding()
        val staged = paused(attachment.request, revision = 2L)
        val wrongWorld = event(sequence = 2, snapshot = staged.copy(world = "foreign"))
        val otherOperation = event(sequence = 2, snapshot = staged).copy(operationId = "foreign")
        for ((invalid, code) in listOf(
            otherOperation to "debug.event-mismatch",
            wrongWorld to "debug.snapshot-mismatch",
        )) {
            val fresh = (state.begin(attachment.request) as? Result.Success)?.value ?: attachment
            val native = RecordedEvents(listOf(event(sequence = 1), invalid))
            val operation = DebugOperation(native, fresh, state, DebugSourceMapper())
            val rejected = operation.events().use { it.toList().last() }
            assertEquals(operation.id, rejected.operationId)
            assertEquals(code, errorCode(rejected.terminal))
            assertEquals("debug.not-attached", errorCode(state.active(attachment.request.run)))
        }
    }

    @Test
    fun publishesAProviderFailureWhenAnAttachmentStreamClosesEarlyOrThrows() {
        val (_, initial) = binding()
        for (events in listOf(emptyList(), listOf(event(sequence = 1)))) {
            for (crash in listOf(false, true)) {
                val state = DebugSessions()
                val attachment = (state.begin(initial.request) as Result.Success).value
                val native = RecordedEvents(events, crash)
                val operation = DebugOperation(native, attachment, state, DebugSourceMapper())
                val last = operation.events().use { it.toList().last() }
                assertEquals(if (events.isEmpty()) 0L else 2L, last.sequence)
                assertEquals("debug.provider", errorCode(last.terminal))
                assertTrue(native.cancelled.get())
                assertEquals("debug.not-attached", errorCode(state.active(initial.request.run)))
            }
        }
    }

    @Test
    fun discardsObsoleteObservationsAndReleasesACompletedDebugger() {
        val (state, attachment) = binding()
        val current = paused(attachment.request, revision = 4L)
        val earlier = current.copy(revision = 3L)
        val checkpoint = DebugCheckpoint(5, "terminated", "process", null, null, null, emptyList())
        val closed = current.copy(revision = 5L, mode = "terminated", checkpoint = checkpoint)
        assertEquals(Result.Success(Unit), state.accept(attachment, current))
        val native =
            RecordedEvents(
                listOf(
                    event(sequence = 1),
                    event(sequence = 2, snapshot = earlier),
                    event(sequence = 3, terminal = Result.success(closed)),
                ),
            )
        val operation = DebugObservationOperation(native, attachment, state, DebugSourceMapper())
        val result = operation.events().use { it.toList() }
        assertEquals(3, result.size)
        assertNull(result[1].snapshot)
        assertNull(result[1].terminal)
        assertEquals(Result.Success(closed), result.last().terminal)
        assertEquals("debug.not-attached", errorCode(state.active(attachment.request.run)))
        assertEquals(Result.Success(Unit), operation.cancel())
        assertTrue(native.cancelled.get())
    }

    @Test
    fun refusesForeignOrObsoleteTerminalObservationEvents() {
        val (state, attachment) = binding()
        val current = paused(attachment.request, revision = 4L)
        assertEquals(Result.Success(Unit), state.accept(attachment, current))
        val wrongSession = event(sequence = 1, snapshot = current.copy(sessionId = "earlier-attachment"))
        val wrongOperation = event(sequence = 1, snapshot = current).copy(operationId = "unrelated")
        val obsolete = event(sequence = 1, terminal = Result.success(current.copy(revision = 3L)))
        val invalids =
            listOf(
                wrongSession to "debug.snapshot-mismatch",
                wrongOperation to "debug.event-mismatch",
                obsolete to "debug.stale-scope",
            )
        for ((invalid, expected) in invalids) {
            val native = RecordedEvents(listOf(invalid))
            val operation = DebugObservationOperation(native, attachment, state, DebugSourceMapper())
            val rejected = operation.events().use { it.toList().single() }
            assertEquals(expected, errorCode(rejected.terminal))
            assertEquals(OperationPhase.FAILED, rejected.phase)
            assertEquals(current, attachment.snapshot)
            assertTrue(native.cancelled.get())
        }
        val failure = debugFailure("sdk.debug-disconnected", "Run endpoint closed.")
        val providerEnded = event(sequence = 2, snapshot = current, terminal = failure)
        val final =
            DebugObservationOperation(RecordedEvents(listOf(providerEnded)), attachment, state, DebugSourceMapper())
        assertEquals(providerEnded.copy(snapshot = null), final.events().use { it.toList().single() })
    }

    private fun binding(): Pair<DebugSessions, DebugAttachment> {
        val workspace = WorkspaceRef("course", root.toUri(), 1)
        val target = TargetRef(workspace, ":game", "client", "sarga", "course-graph", SourceDialect.KOTLIN)
        val build = ArtefactRef(root.resolve("Course.splan").toUri(), "splan", "course-cook", target, "build", null)
        val run = RunRef("run", build, "local-desktop", "client", "102")
        val grant = ActionGrant(workspace, "debug.attach", true, target.graphFingerprint, "approved")
        val request = DebugRequest(run, "course", build.identity, grant)
        val state = DebugSessions()
        return state to (state.begin(request) as Result.Success).value
    }

    private fun paused(
        request: DebugRequest,
        revision: Long,
    ): DebugSnapshot =
        DebugSnapshot(
            request.run,
            "paused",
            revision,
            CapabilitySet(setOf("variables", "debug.observe"), emptyMap(), "course"),
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            "course-debug",
            request.world,
        )

    private fun event(
        sequence: Long,
        snapshot: DebugSnapshot? = null,
        terminal: Result<DebugSnapshot>? = null,
    ): OperationEvent<DebugSnapshot> {
        val phase =
            when (terminal) {
                is Result.Success -> OperationPhase.COMPLETED
                is Result.Failure -> OperationPhase.FAILED
                null -> OperationPhase.RUNNING
            }
        return OperationEvent("sdk-debug", sequence, "debug", phase, null, emptyList(), emptyList(), terminal, snapshot)
    }

    private fun errorCode(result: Result<*>?): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private class RecordedEvents(
        private val history: List<OperationEvent<DebugSnapshot>>,
        private val crash: Boolean = false,
    ) : Operation<DebugSnapshot> {
        override val id = "sdk-debug"
        val cancelled = AtomicBoolean()

        override fun events(): Stream<OperationEvent<DebugSnapshot>> {
            if (crash) {
                val disconnected =
                    Stream.generate<OperationEvent<DebugSnapshot>> {
                        error(
                            "SDK observation channel disconnected.",
                        )
                    }
                return Stream.concat(history.stream(), disconnected)
            }
            return history.stream()
        }

        override fun cancel(): Result<Unit> {
            cancelled.set(true)
            return Result.success(Unit)
        }
    }
}
