package aurora.dreamiverse.sarga.ide.service.verification.testing

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration
import java.util.stream.Stream

class TestOperationEvidenceTest {
    private val id = "course-smoke"
    private val workspace = WorkspaceRef("course", URI.create("file:///course"), 1)
    private val target = TargetRef(workspace, ":game", "client", "sarga", "graph", SourceDialect.KOTLIN)
    private val grant = ActionGrant(workspace, "testing.run", true, target.graphFingerprint, "selected")
    private val destination =
        RunDestination(
            "local",
            "desktop",
            "local",
            "test host",
            "arm64",
            CapabilitySet(setOf("run"), emptyMap(), "selected"),
        )
    private val task = ":game:sargaTest__client"
    private val test = TestCaseRef(task, "Sarga Gradle", target, emptyList(), null, task)
    private val request = TestRunRequest(listOf(test), null, listOf(destination), grant)
    private val log = ArtefactRef(URI.create("file:///course/build/smoke.log"), "log", "log-revision", target, id, null)
    private val case =
        TestCaseResult(test, null, destination, "failed", Duration.ofMillis(70), emptyList(), listOf(log))

    @Test
    fun rejectsMalformedSdkEvidenceAndSuppressesItFromLaterEvents() {
        val report = TestRunResult(id, request, listOf(case), emptyList())
        val running =
            OperationEvent(id, 0, "test.case", OperationPhase.RUNNING, 80, listOf(log), emptyList(), null, report)
        val terminal =
            running.copy(
                sequence = 1,
                phase = OperationPhase.COMPLETED,
                terminal = Result.Success(report),
                snapshot = null,
            )
        val invalids =
            listOf(
                running.copy(operationId = "earlier-run"),
                running.copy(sequence = -1),
                running.copy(outputs = listOf(log.copy(uri = URI("smoke.log")))),
                running.copy(outputs = listOf(log.copy(target = target.copy(target = "server")))),
                running.copy(outputs = listOf(log.copy(producer = "earlier-run"))),
                running.copy(snapshot = report.copy(id = "earlier-run")),
                running.copy(snapshot = report.copy(cases = listOf(case.copy(status = "success")))),
            )
        for (invalid in invalids) {
            val native = RecordedEvents(invalid, terminal)
            val operation = TestOperation(native, request, TestResults())
            val (corrupt, stopped) = operation.events().use { it.toList() }
            assertEquals(id, corrupt.operationId)
            assertEquals(OperationPhase.FAILED, corrupt.phase)
            assertTrue(corrupt.outputs.isEmpty() && stopped.outputs.isEmpty())
            assertNull(corrupt.snapshot)
            assertNull(corrupt.terminal)
            assertEquals(
                "testing.run-evidence",
                assertInstanceOf(Result.Failure::class.java, stopped.terminal).diagnostics.single().code,
            )
        }
        val native = RecordedEvents(running, terminal)
        val accepted = TestOperation(native, request, TestResults())
        assertEquals(listOf(running, terminal), accepted.events().use { it.toList() })
        assertEquals(Result.Success(Unit), accepted.cancel())
        assertTrue(native.cancelled)
    }

    @Test
    fun reportsGradleCancellationAndSkippedTasksUsingTheirActualEvents() {
        val command = BuildRequest(target, "test", "main", "desktop", "arm64", null, task, grant)
        val build = BuildOutput(command, null, emptyList(), false, emptyList())
        val elapsed = Duration.ofMillis(16)
        val begin =
            OperationEvent<BuildOutput>(
                id,
                0,
                task,
                OperationPhase.RUNNING,
                null,
                emptyList(),
                emptyList(),
                null,
            )
        val completed = begin.copy(sequence = 2, phase = OperationPhase.COMPLETED, terminal = Result.Success(build))
        val foreign =
            listOf(
                log.copy(producer = "another-task"),
                log.copy(target = target.copy(target = "server")),
                log.copy(identity = ""),
            )
        val skipped =
            begin.copy(
                sequence = 1,
                phase = OperationPhase.SKIPPED,
                elapsed = elapsed,
                outputs =
                    listOf(log) + foreign,
            )
        val native = RecordedEvents(begin, skipped, completed)
        val projected = GradleTestOperation(native, request, test, destination, task)
        val events = projected.events().use { it.toList() }
        val run = checkNotNull(events.last().snapshot).cases.single()
        assertEquals("skipped", run.status)
        assertEquals(elapsed, run.duration)
        assertEquals(listOf(log), run.evidence)
        assertEquals(Result.Success(Unit), projected.cancel())
        assertTrue(native.cancelled)

        val error = testFailure("GRADLE_INTERRUPTED", "The test run was interrupted.")
        val cancelled = completed.copy(phase = OperationPhase.CANCELLED, terminal = error)
        val interruption = GradleTestOperation(RecordedEvents(begin, cancelled), request, test, destination, task)
        val stopped = interruption.events().use { it.toList().last() }
        assertEquals(error, stopped.terminal)
        assertEquals("cancelled", checkNotNull(stopped.snapshot).cases.single().status)
        assertEquals(error.diagnostics, stopped.snapshot?.diagnostics)
        val missing = GradleTestOperation(RecordedEvents(begin, completed), request, test, destination, task)
        val noReport = checkNotNull(missing.events().use { it.toList().last().snapshot })
        assertEquals("not-run", noReport.cases.single().status)
    }

    // These malformed and interrupted event transcripts exercise paths that cannot be induced reliably on the SDK.
    private inner class RecordedEvents<T>(
        private vararg val events: OperationEvent<T>,
    ) : Operation<T> {
        override val id = this@TestOperationEvidenceTest.id
        var cancelled = false
            private set

        override fun events(): Stream<OperationEvent<T>> = Stream.of(*events)

        override fun cancel(): Result<Unit> {
            cancelled = true
            return Result.Success(Unit)
        }
    }
}
