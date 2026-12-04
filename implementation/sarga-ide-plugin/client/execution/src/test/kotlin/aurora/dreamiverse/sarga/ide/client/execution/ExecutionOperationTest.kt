package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.stream.Stream

class ExecutionOperationTest {
    @Test
    fun `cancels the active build and prevents a launch even when the child still reports success`() {
        val entered = CompletableFuture<Unit>()
        val returned = CompletableFuture<Unit>()
        val cancelled = AtomicBoolean()
        val launched = AtomicBoolean()
        // The installed SDK cannot deterministically place cancellation on this native completion boundary.
        val provider = object : Operation<String> {
            override val id = "build"

            override fun events(): Stream<OperationEvent<String>> {
                entered.complete(Unit)
                return Stream.generate {
                    returned.get(5, TimeUnit.SECONDS)
                    event(id, Result.success("verified build"))
                }.limit(1)
            }

            override fun cancel(): Result<Unit> {
                cancelled.set(true)
                returned.complete(Unit)
                return Result.success(Unit)
            }
        }
        val operation = ExecutionOperation<String>("build-and-run") {
            await(startChild { provider })
            startChild {
                launched.set(true)
                provider
            }
        }
        entered.get(5, TimeUnit.SECONDS)
        assertEquals(Result.success(Unit), operation.cancel())
        val complete = operation.events().use { it.toList() }
        assertTrue(cancelled.get())
        assertFalse(launched.get())
        assertEquals(OperationPhase.CANCELLED, complete.last().phase)
        assertEquals("execution.cancelled", (complete.last().terminal as Result.Failure).diagnostics.single().code)
        assertEquals(complete, operation.events().use { it.toList() })
    }

    @Test
    fun `preserves the native reason and measured time when the run fails`() {
        val failure = Diagnostic("engine.launch", "error", "Could not read the initial scene.", null, null, null)
        val terminal = Result.Failure(listOf(failure))
        val child = object : Operation<String> {
            override val id = "run"

            override fun events(): Stream<OperationEvent<String>> = Stream.of(event(id, terminal).copy(
                phase = OperationPhase.FAILED, diagnostics = listOf(failure), elapsed = Duration.ofMillis(120),
            ))

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }
        val operation = ExecutionOperation<String>("build-and-run") { finishWith(startChild { child }) }
        val result = operation.events().use { it.toList().last() }
        assertEquals(terminal, result.terminal)
        assertEquals(listOf(failure), result.diagnostics)
        assertEquals(Duration.ofMillis(120), result.elapsed)
        assertEquals(operation.id, result.operationId)
    }

    @Test
    fun refusesApprovalFromAnotherActionOrWorkspaceRevision() {
        val workspace = WorkspaceRef("course", URI.create("file:///course"), 1)
        val target = TargetRef(workspace, ":game", "client", "sarga", "graph", SourceDialect.KOTLIN)
        val grant = ActionGrant(workspace, "run", true, target.graphFingerprint, "selected")
        val invalids =
            listOf(
                null,
                grant.copy(trusted = false),
                grant.copy(action = "debug.attach"),
                grant.copy(workspace = workspace.copy(revision = 2)),
                grant.copy(confirmation = ""),
                grant.copy(selectionFingerprint = ""),
                grant.copy(selectionFingerprint = "earlier"),
            )
        for (invalid in invalids) {
            val operation =
                ExecutionOperation<String>("run") {
                    approve(invalid, target, "run")
                    error("An unrelated approval reached launch.")
                }
            assertEquals("execution.unapproved", failure(operation))
            assertEquals(Result.Success(Unit), operation.cancel())
        }
    }

    @Test
    fun rejectsMissingAndMismatchedOperationRecordsAndCancelsTheirProvider() {
        val missing = Child()
        val wrong = Child(event("old-process", Result.Success("finished")))
        val interrupted = IllegalStateException("The selected provider disconnected.")
        val throwing = Child(failure = interrupted)
        val cases =
            listOf(
                missing to "execution.missing-result",
                wrong to "execution.event-mismatch",
                throwing to "execution.provider",
            )
        for ((provider, code) in cases) {
            val operation = ExecutionOperation<String>("run") { finishWith(startChild { provider }) }
            assertEquals(code, failure(operation))
            assertTrue(provider.cancelled)
        }
    }

    @Test
    fun cancelsBeforeTheBuildProviderStartsAndKeepsTheSameTerminalResult() {
        val started = CompletableFuture<Unit>()
        val resume = CompletableFuture<Unit>()
        val operation =
            ExecutionOperation<String>("run") {
                started.complete(Unit)
                resume.get(5, TimeUnit.SECONDS)
                finishWith(startChild { Child(event("run", Result.Success("unexpected launch"))) })
            }
        started.get(5, TimeUnit.SECONDS)
        try {
            assertEquals(Result.Success(Unit), operation.cancel())
            assertEquals(Result.Success(Unit), operation.cancel())
        } finally {
            resume.complete(Unit)
        }
        assertEquals("execution.cancelled", failure(operation))
    }

    @Test
    fun leavesAProviderRunningWhenItsCancellationIsRefused() {
        val started = CompletableFuture<Unit>()
        val resume = CompletableFuture<Unit>()
        val denied =
            Result.Failure(
                listOf(Diagnostic("engine.stop", "error", "The process cannot stop yet.", null, null, null)),
            )
        val child =
            object : Operation<String> {
                override val id = "run"

                override fun events(): Stream<OperationEvent<String>> =
                    Stream
                        .generate {
                            started.complete(Unit)
                            resume.get(5, TimeUnit.SECONDS)
                            event(id, Result.Success("completed"))
                        }.limit(1)

                override fun cancel(): Result<Unit> = denied
            }
        val operation = ExecutionOperation<String>("run") { finishWith(startChild { child }) }
        started.get(5, TimeUnit.SECONDS)
        try {
            assertEquals(denied, operation.cancel())
        } finally {
            resume.complete(Unit)
        }
        assertEquals(Result.Success("completed"), operation.events().use { it.toList().last().terminal })
    }

    @Test
    fun ignoresAnExceptionAfterTheTerminalProviderResult() {
        val started =
            event(
                "run",
                Result.Success("complete"),
            ).copy(phase = OperationPhase.RUNNING, terminal = null, snapshot = "early")
        val finished = event("run", Result.Success("complete")).copy(sequence = 1)
        val provider = Child(started, finished)
        val operation =
            ExecutionOperation<String>("run") {
                val child = startChild { provider }
                val observed = await(child)
                finishWith(Child(event("run", Result.Success(observed))))
                throw IllegalStateException()
            }
        assertEquals(Result.Success("complete"), operation.events().use { it.toList().last().terminal })
        assertFalse(provider.cancelled)
        assertEquals(Result.Success(Unit), operation.cancel())
    }

    @Test
    fun waitsForTheReviewedRunningSnapshotAndPreservesOrderedEvidence() {
        val early =
            event(
                "run",
                Result.Success("terminal"),
            ).copy(phase = OperationPhase.RUNNING, terminal = null, snapshot = "queued")
        val ready = early.copy(sequence = 1, snapshot = "ready")
        val later = event("run", Result.Success("complete")).copy(sequence = 2)
        val provider = Child(early, ready, later)
        val operation =
            ExecutionOperation<String>("run") {
                val child = startChild { provider }
                check(await(child) { it == "ready" } == "ready")
                finishWith(Child(later))
            }
        val events = operation.events().use { it.toList() }
        assertEquals(Result.Success("complete"), events.last().terminal)
        assertEquals(listOf(0L, 1, 2, 3), events.map { it.sequence })
        assertFalse(provider.cancelled)
    }

    private fun failure(operation: Operation<String>): String =
        (operation.events().use { it.toList().last().terminal } as Result.Failure).diagnostics.single().code

    // Recorded operation events make transport corruption and disconnection deterministic.
    private class Child(
        private vararg val events: OperationEvent<String>,
        private val failure: Exception? = null,
    ) : Operation<String> {
        override val id = "run"
        var cancelled = false
            private set

        override fun events(): Stream<OperationEvent<String>> {
            failure?.let { throw it }
            return Stream.of(*events)
        }

        override fun cancel(): Result<Unit> {
            cancelled = true
            return Result.Success(Unit)
        }
    }

    private fun event(id: String, terminal: Result<String>) =
        OperationEvent(id, 0, "native-runtime", OperationPhase.COMPLETED, 100, emptyList(), emptyList(), terminal)
}
