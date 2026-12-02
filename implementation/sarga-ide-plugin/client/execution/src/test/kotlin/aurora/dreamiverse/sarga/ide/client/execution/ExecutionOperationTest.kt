package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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

    private fun event(id: String, terminal: Result<String>) =
        OperationEvent(id, 0, "native-runtime", OperationPhase.COMPLETED, 100, emptyList(), emptyList(), terminal)
}
