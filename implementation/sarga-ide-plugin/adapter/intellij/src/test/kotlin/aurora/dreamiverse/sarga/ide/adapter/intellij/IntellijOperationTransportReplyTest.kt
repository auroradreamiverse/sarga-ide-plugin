package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture

internal class IntellijOperationTransportReplyTest : IntellijNativeReplyTestCase() {
    private val request = mapOf("id" to "build-arrival")
    private val stage = "resolve-arrival"
    private val diagnostic = Diagnostic("STALE_BUILD", "error", "Review the current compiled graph.", null, null, null)

    fun testOperationCancellationCancelsTheOutstandingNativeReplyAndRemovesItsProgressSubscription() {
        val token = CompletableDeferred<String>()
        val pending = CompletableFuture<JsonObject>()
        nativeExchange("cancelOperation") { body ->
            val input = decode<WorkflowInput<Map<String, String>>>(body)
            assertEquals(request, input.input)
            token.complete(input.progressToken)
            pending
        }
        interact(20_000) {
            coroutineScope {
                val started =
                    async {
                        requests.run<Unit>("Cancel Course build", request, send = SargaWorkflowServer::cancelOperation)
                    }
                val id = withTimeout(12_000) { token.await() }
                val progress =
                    SargaProgress(stage, 50, emptyList(), emptyList(), null, OperationPhase.RUNNING, "build-9")
                assertTrue(requests.progress(id, progress))
                started.cancelAndJoin()
                assertFalse(requests.progress(id, progress))
                assertTrue(pending.isCancelled)
            }
        }
    }

    fun testProviderFailureBeforeAnOperationStartsDoesNotRetainTheObserver() {
        var registered: String? = null
        nativeExchange("cancelOperation") { body ->
            val input = decode<WorkflowInput<Map<String, String>>>(body)
            assertEquals(request, input.input)
            registered = input.progressToken
            throw UnsupportedOperationException("The selected operation has already completed.")
        }
        val failure =
            interact {
                runCatching {
                    requests.run<Unit>(
                        "Cancel Course build",
                        request,
                        send = SargaWorkflowServer::cancelOperation,
                    )
                }.exceptionOrNull()
            }
        val causes = generateSequence(failure, Throwable::cause).mapNotNull(Throwable::message).toList()
        assertTrue(causes.any { it.contains("The selected operation has already completed.") })
        assertFalse(
            requests.progress(
                checkNotNull(registered),
                SargaProgress(stage, 12, emptyList(), emptyList(), null, OperationPhase.RUNNING, "build-9"),
            ),
        )
    }

    fun testProgressStaysBoundToTheCurrentOperationAndHandlesMissingAndNonmonotonicPercentages() {
        val observed = mutableListOf<SargaProgress>()
        val stages =
            listOf(null, 0, 40, 30, 125, -10, 100).mapIndexed { index, percent ->
                SargaProgress(
                    "arrival-$index",
                    percent,
                    emptyList(),
                    emptyList(),
                    null,
                    OperationPhase.RUNNING,
                    "build-9",
                )
            }
        nativeExchange("cancelOperation") { body ->
            val input = decode<WorkflowInput<Map<String, String>>>(body)
            for (event in stages) {
                assertFalse(requests.progress("another-operation", event))
                assertTrue(requests.progress(input.progressToken, event))
            }
            CompletableFuture.completedFuture(reply(Unit))
        }
        interact {
            requests.run<Unit>(
                "Cancel Course build",
                request,
                observe = { observed += it },
                send = SargaWorkflowServer::cancelOperation,
            )
        }
        assertEquals(stages, observed)
    }

    fun testOperationWithoutAValueReportsEveryProviderDiagnosticInItsReportedOrder() {
        val secondary = diagnostic.copy(code = "NATIVE_ENTRY_STALE", message = "Select the authored entry again.")
        nativeExchange("cancelOperation") {
            CompletableFuture.completedFuture(reply(null, listOf(diagnostic, secondary), OperationPhase.FAILED))
        }
        val failure =
            interact {
                runCatching {
                    requests.run<Unit>(
                        "Cancel Course build",
                        request,
                        send = SargaWorkflowServer::cancelOperation,
                    )
                }.exceptionOrNull()
            }
        assertEquals(
            listOf(diagnostic.description(), secondary.description()).joinToString("\n"),
            failure?.message,
        )
    }

    fun testOperationWithoutAValueOrProviderDiagnosticsHasAnExplicitFallback() {
        nativeExchange(
            "cancelOperation",
        ) { CompletableFuture.completedFuture(reply(null, phase = OperationPhase.FAILED)) }
        val failure =
            interact {
                runCatching {
                    requests.run<Unit>(
                        "Cancel Course build",
                        request,
                        send = SargaWorkflowServer::cancelOperation,
                    )
                }.exceptionOrNull()
            }
        assertEquals("Sarga did not report a result.", failure?.message)
    }
}
