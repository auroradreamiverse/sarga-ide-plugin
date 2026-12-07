package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonObject
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.ui.Messages
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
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

    fun testMalformedProgressDoesNotPreventTheSameOperationFromDeliveringItsNextUpdate() {
        val events = mutableListOf<SargaProgress>()
        val report = SargaProgress(stage, 75, emptyList(), emptyList(), null, OperationPhase.RUNNING, "build-9")
        nativeExchange("cancelOperation") {
            val packet = decode<WorkflowInput<Map<String, String>>>(it)
            assertTrue(requests.progress(packet.progressToken, "Invalid native progress notification"))
            assertTrue(requests.progress(packet.progressToken, report))
            CompletableFuture.completedFuture(reply(Unit))
        }
        interact {
            requests.run<Unit>(
                "Cancel Course build",
                request,
                observe = { events += it },
                send = SargaWorkflowServer::cancelOperation,
            )
        }
        assertEquals(listOf(report), events)
    }

    fun testMissingNativeProjectReplyPreservesTheConnectionErrorWithoutInventingAWorkspace() {
        val workspace = workspace()
        nativeExchange("currentProject") {
            assertEquals(workspace, decode<WorkspaceRef>(it))
            CompletableFuture.completedFuture<SargaReply<ProjectSnapshot>>(null)
        }
        val error =
            interact { runCatching { requests.read { it.currentProject(workspace) } }.exceptionOrNull()?.message }
        assertEquals("The Sarga language server did not return a result.", error)
    }

    fun testUntrustedProjectCannotOpenAnApprovalDialogForAMutatingSdkRequest() =
        withTrustChecks(initiallyTrusted = false) {
            val error =
                withReview({ note -> error("An untrusted project opened a review: $note") }) {
                    interact {
                        runCatching {
                            requests.review(workspace(), "project.create", "review-r9", "Review creation")
                        }.exceptionOrNull()?.message
                    }
                }
            assertEquals("Trust the IntelliJ project before applying files or running a Sarga action.", error)
        }

    fun testTrustRevokedDuringApprovalDoesNotMintAnSdkGrant() =
        withTrustChecks(initiallyTrusted = true) {
            val workspace = workspace()
            val error =
                withReview({ note ->
                    assertEquals("Review the current Course project.", note)
                    TrustedProjects.setProjectTrusted(project, false)
                    Messages.YES
                }) {
                    interact {
                        runCatching {
                            requests.review(
                                workspace,
                                "gradle.import",
                                "graph-r9",
                                "Review the current Course project.",
                            )
                        }.exceptionOrNull()?.message
                    }
                }
            assertEquals("Trust the IntelliJ project before applying files or running a Sarga action.", error)
        }

    private fun workspace() = WorkspaceRef("course", Path.of(checkNotNull(project.basePath)).toUri(), 9)

    private fun withTrustChecks(
        initiallyTrusted: Boolean,
        block: () -> Unit,
    ) {
        val property = "idea.trust.headless.disabled"
        val previous = System.setProperty(property, "false")
        val trust = TrustedProjects.isProjectTrusted(project)
        try {
            TrustedProjects.setProjectTrusted(project, initiallyTrusted)
            assertEquals(initiallyTrusted, TrustedProjects.isProjectTrusted(project))
            block()
        } finally {
            TrustedProjects.setProjectTrusted(project, trust)
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }
}
