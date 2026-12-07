package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.stream.Stream

class WorkflowOperationBoundaryTest {
    @Test
    fun keepsActiveMenusAndLogsBoundToTheWorkspaceThatAdmittedTheOperation(
        @TempDir project: Path,
    ) {
        val folder = project.toRealPath()
        Files.writeString(folder.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val reading = CountDownLatch(1)
        val progress = CountDownLatch(1)
        val emit = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val log = Files.writeString(folder.resolve("prepare.log"), "Resolved the workspace dependencies.\n")
        val receipt = ArtefactRef(log.toUri(), "text/plain", "dependency-log", null, null, null)
        val id = "prepare-review-dependencies"
        val notices = listOf(Diagnostic("prepare.log", "information", "Read the dependency log.", null, null, receipt))
        val active = OperationEvent<String>(id, 1, "resolve", OperationPhase.RUNNING, 60, emptyList(), notices, null)
        val completed =
            active.copy(
                sequence = 2,
                phase = OperationPhase.COMPLETED,
                terminal = Result.success("resolved"),
            )
        // A real provider stream cannot be paused at the exact progress and workspace-close boundaries.
        val operation =
            object : Operation<String> {
                override val id = active.operationId

                override fun events(): Stream<OperationEvent<String>> =
                    Stream.of(active, completed).peek { event ->
                        if (event === active) {
                            reading.countDown()
                            check(emit.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                        } else {
                            progress.countDown()
                            check(finish.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                        }
                    }

                override fun cancel(): Result<Unit> {
                    emit.countDown()
                    finish.countDown()
                    return Result.success(Unit)
                }
            }
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, changed = {}).use { workspaces ->
                val owner = (workspaces.open(folder.toUri()) as Result.Success).value.workspace
                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    WorkflowOperations(executor, { null }, { true }).use { workflows ->
                        val menus = WorkflowActionContext(workspaces, workflows, clients)
                        val request = ActionWorkflowSelection(operationId = id)
                        val response = workflows.run(null, workspace = owner) { Result.success(operation) }
                        try {
                            assertTrue(reading.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                            val admitted = (menus.resolve(owner, request) as Result.Success).value
                            val pending = admitted.actions.single { it.id == "operation.logs" }
                            assertEquals("actions.prerequisite", pending.diagnostic?.code)
                            val cancel =
                                admitted.actions
                                    .single { it.id == "operation.cancel" }
                                    .candidates
                                    .single()
                            assertEquals(id, cancel.workflow?.active?.id)
                            assertNull(cancel.workflow?.active?.progress)
                            emit.countDown()
                            assertTrue(progress.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                            val context = (menus.resolve(null, request) as Result.Success).value
                            assertEquals(owner, context.scope.workspace)
                            assertEquals(request, context.scope.workflow)
                            val logs = context.actions.single { it.id == "operation.logs" }
                            assertNull(logs.diagnostic)
                            assertEquals(
                                listOf(receipt),
                                logs.candidates
                                    .single()
                                    .workflow
                                    ?.artefacts,
                            )
                            assertEquals(
                                60,
                                logs.candidates
                                    .single()
                                    .workflow
                                    ?.active
                                    ?.progress
                                    ?.percent,
                            )
                            val foreign = owner.copy(revision = owner.revision + 1)
                            val unowned = menus.resolve(foreign, request) as Result.Failure
                            assertEquals("operation.unavailable", unowned.diagnostics.single().code)

                            workspaces.remove(folder.toUri())
                            val closed = menus.resolve(owner, request) as Result.Failure
                            assertEquals("actions.workspace-stale", closed.diagnostics.single().code)
                        } finally {
                            emit.countDown()
                            finish.countDown()
                        }
                        assertEquals("resolved", response.get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS).value)
                    }
                }
            }
        }
    }

    @Test
    fun refusesToAdmitAnOperationBeforeTheEditorSessionIsReady() {
        WorkflowOperations(Runnable::run, { null }, { false }).use { workflows ->
            val response = workflows.run<String>("review-frame") { error("The editor session is still starting.") }
            val refused =
                assertThrows(ExecutionException::class.java) {
                    response.get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS)
                }
            val protocol = assertInstanceOf(ResponseErrorException::class.java, refused.cause)
            assertEquals(ResponseErrorCode.ServerNotInitialized.value, protocol.responseError.code)
        }
    }

    @Test
    fun refusesATerminalResultDeliveredForTheWrongOperation() {
        val event =
            OperationEvent(
                "earlier-render",
                1,
                "render",
                OperationPhase.COMPLETED,
                null,
                emptyList(),
                emptyList(),
                Result.success("earlier frame"),
            )
        val operation = LostEventStream("reviewed-render", event)
        WorkflowOperations(Runnable::run, { null }, { true }).use { workflows ->
            val result =
                workflows
                    .run(
                        "render-preview",
                    ) { Result.success(operation) }
                    .get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS)
            assertNull(result.value)
            assertEquals(operation.id, result.operationId)
            assertEquals(OperationPhase.FAILED, result.phase)
            assertEquals("operation.missing-result", result.diagnostics.single().code)
            assertTrue(operation.cancelled)
            val completed = assertInstanceOf(Result.Failure::class.java, workflows.cancel(operation.id))
            assertEquals("operation.unavailable", completed.diagnostics.single().code)
        }
    }

    @Test
    fun cancelsTheOperationWhenItsEventStreamClosesBeforeATerminalResult() {
        val operationId = "build-previews"
        val event =
            OperationEvent<String>(
                operationId,
                1,
                "build",
                OperationPhase.RUNNING,
                null,
                emptyList(),
                emptyList(),
                null,
            )
        val operation = LostEventStream(operationId, event)
        WorkflowOperations(Runnable::run, { null }, { true }).use { workflows ->
            val result =
                workflows
                    .run(
                        "previews",
                    ) { Result.success(operation) }
                    .get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS)
            assertNull(result.value)
            assertEquals(operationId, result.operationId)
            assertEquals("operation.missing-result", result.diagnostics.single().code)
            assertTrue(operation.cancelled)
        }
    }

    @Test
    fun doesNotStartARequestCancelledBeforeAdmission() {
        val queued = LinkedBlockingQueue<Runnable>()
        WorkflowOperations({ queued.add(it) }, { null }, { true }).use { workflows ->
            var admitted = false
            val request =
                workflows.run<String>("queued-render") {
                    admitted = true
                    error("A cancelled queue entry must leave the SDK idle.")
                }
            assertTrue(request.cancel(false))
            queued.remove().run()
            assertFalse(admitted)
            assertTrue(request.isCancelled)
        }
    }

    @Test
    fun interruptsTheOutstandingPageReadWhenTheEditorCancels() {
        val started = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            WorkflowOperations(executor, { null }, { true }).use { workflows ->
                val request =
                    workflows.readCancellable { checkpoint ->
                        started.countDown()
                        try {
                            check(waiting.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                        } catch (failure: InterruptedException) {
                            interrupted.countDown()
                            throw failure
                        }
                        checkpoint()
                        Result.success("storyboard page")
                    }
                try {
                    assertTrue(started.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                    assertTrue(request.cancel(true))
                    assertTrue(interrupted.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                    assertTrue(request.isCancelled)
                } finally {
                    waiting.countDown()
                }
            }
        }
    }

    @Test
    fun refusesToPublishAnOutstandingPageAfterTheEditorSessionCloses() {
        val entered = CountDownLatch(1)
        val received = CountDownLatch(1)
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            WorkflowOperations(executor, { null }, { true }).use { workflows ->
                val request =
                    workflows.readCancellable {
                        entered.countDown()
                        check(received.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                        Result.success("Saved frame from the closed workspace")
                    }
                try {
                    assertTrue(entered.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                    workflows.close()
                } finally {
                    received.countDown()
                }
                val rejected =
                    assertThrows(ExecutionException::class.java) {
                        request.get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS)
                    }
                val protocol = assertInstanceOf(ResponseErrorException::class.java, rejected.cause)
                assertEquals(ResponseErrorCode.RequestCancelled.value, protocol.responseError.code)
            }
        }
    }

    @Test
    fun refusesToPublishAnOperationWithAnEmptyTransportStream() {
        val operation = LostEventStream("preview-render", event = null)
        WorkflowOperations(Runnable::run, { null }, { true }).use { workflows ->
            val reply = workflows.run("preview") { Result.success(operation) }.join()
            assertNull(reply.value)
            assertEquals(operation.id, reply.operationId)
            assertEquals(OperationPhase.FAILED, reply.phase)
            assertEquals("operation.missing-result", reply.diagnostics.single().code)
            assertTrue(operation.streamRead)
            assertTrue(operation.cancelled)
            val expired = assertInstanceOf(Result.Failure::class.java, workflows.active(operation.id, null))
            assertEquals("operation.unavailable", expired.diagnostics.single().code)
        }
    }

    @Test
    fun cancelsTheQueuedProjectPageBeforeItsProviderIsCalled() {
        val queued = LinkedBlockingQueue<Runnable>()
        WorkflowOperations({ queued.add(it) }, { null }, { true }).use { workflows ->
            var read = false
            val response =
                workflows.readCancellable {
                    read = true
                    Result.success("storyboard page")
                }
            assertTrue(response.cancel(false))
            queued.remove().run()
            assertTrue(response.isCancelled)
            assertFalse(read)
            assertTrue(queued.isEmpty())
        }
    }

    @Test
    fun cancelsAnActiveOperationWhenTheEditorClosesBeforeProgressArrives() {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val nativeId = "reviewed-background-render"
        val event =
            OperationEvent<String>(nativeId, 1, "render", OperationPhase.RUNNING, 20, emptyList(), emptyList(), null)
        val operation =
            LostEventStream(nativeId, event, beforeEvent = {
                reading.countDown()
                check(release.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
            })
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            WorkflowOperations(executor, { null }, { true }).use { workflows ->
                val request = workflows.run("preview") { Result.success(operation) }
                try {
                    assertTrue(reading.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                    val view = workflows.active(nativeId, null) as Result.Success
                    assertEquals(nativeId, view.value.id)
                    assertNull(view.value.progress)
                    workflows.close()
                    assertTrue(operation.cancellation.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                } finally {
                    release.countDown()
                }
                val failure =
                    assertThrows(ExecutionException::class.java) {
                        request.get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS)
                    }
                val protocol = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
                assertEquals(ResponseErrorCode.RequestCancelled.value, protocol.responseError.code)
                val expired = assertInstanceOf(Result.Failure::class.java, workflows.active(nativeId, null))
                assertEquals("operation.unavailable", expired.diagnostics.single().code)
            }
        }
    }

    @Test
    fun refusesAQueuedPageWhenTheEditorClosesBeforeTheReadStarts() {
        val queue = LinkedBlockingQueue<Runnable>()
        WorkflowOperations({ queue.add(it) }, { null }, { true }).use { workflows ->
            val request = workflows.readCancellable<String> { error("The SDK should never read the queued page.") }
            workflows.close()
            queue.remove().run()
            val rejected =
                assertThrows(ExecutionException::class.java) {
                    request.get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS)
                }
            val protocol = assertInstanceOf(ResponseErrorException::class.java, rejected.cause)
            assertEquals(ResponseErrorCode.InvalidRequest.value, protocol.responseError.code)
        }
    }

    @Test
    fun cancelsTheJustAdmittedOperationWhenTheEditorClosesDuringAdmission() {
        val id = "render-at-shutdown"
        val event =
            OperationEvent<String>(id, 1, "render", OperationPhase.RUNNING, null, emptyList(), emptyList(), null)
        val operation = LostEventStream(id, event)
        WorkflowOperations(Runnable::run, { null }, { true }).use { workflows ->
            val response =
                workflows.run("render") {
                    workflows.close()
                    Result.success(operation)
                }
            val failure =
                assertThrows(ExecutionException::class.java) { response.get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS) }
            val protocol = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
            assertEquals(ResponseErrorCode.RequestCancelled.value, protocol.responseError.code)
            assertTrue(operation.cancelled)
            assertFalse(operation.streamRead)
        }
    }

    @Test
    fun cancelsAnOperationWhoseEventChannelFailsWhileBeingRead() {
        val id = "disconnected-render"
        val event =
            OperationEvent<String>(id, 1, "render", OperationPhase.RUNNING, null, emptyList(), emptyList(), null)
        val error = java.io.IOException("The renderer closed its event channel.")
        val operation = LostEventStream(id, event, error)
        WorkflowOperations(Runnable::run, { null }, { true }).use { workflows ->
            val response = workflows.run("render") { Result.success(operation) }
            val failure =
                assertThrows(ExecutionException::class.java) { response.get(OPERATION_TEST_SECONDS, TimeUnit.SECONDS) }
            assertEquals(error, failure.cause)
            assertTrue(operation.cancelled)
            assertTrue(operation.streamRead)
        }
    }

    @Test
    fun releasesAnOperationAdmittedAfterTheEditorCancelledItsRequest() {
        val opening = CountDownLatch(1)
        val admitted = CountDownLatch(1)
        val id = "render-opening"
        val event =
            OperationEvent<String>(id, 1, "render", OperationPhase.RUNNING, null, emptyList(), emptyList(), null)
        val operation = LostEventStream(id, event)
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            WorkflowOperations(executor, { null }, { true }).use { workflows ->
                val future =
                    workflows.run("render") {
                        opening.countDown()
                        check(admitted.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                        Result.success(operation)
                    }
                try {
                    assertTrue(opening.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                    assertTrue(future.cancel(true))
                } finally {
                    admitted.countDown()
                }
                assertTrue(operation.cancellation.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                assertFalse(operation.streamRead)
            }
        }
        assertTrue(operation.cancelled)
    }

    @Test
    fun cancelsTheProviderWhenTheEditorCancelsAfterProgressCollectionBegins() {
        val reading = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val id = "render-active"
        val event =
            OperationEvent<String>(id, 1, "render", OperationPhase.RUNNING, null, emptyList(), emptyList(), null)
        val operation =
            LostEventStream(id, event, beforeEvent = {
                reading.countDown()
                check(delivered.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
            })
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            WorkflowOperations(executor, { null }, { true }).use { workflows ->
                val future = workflows.run("render") { Result.success(operation) }
                try {
                    assertTrue(reading.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                    assertTrue(future.cancel(true))
                    assertTrue(operation.cancellation.await(OPERATION_TEST_SECONDS, TimeUnit.SECONDS))
                } finally {
                    delivered.countDown()
                }
            }
        }
        assertTrue(operation.cancelled)
        assertTrue(operation.streamRead)
    }
}

// These streams exercise recovery when a transport ends early or delivers the wrong operation ID.
private class LostEventStream(
    override val id: String,
    private val event: OperationEvent<String>?,
    private val failure: java.io.IOException? = null,
    private val beforeEvent: () -> Unit = {},
) : Operation<String> {
    val cancellation = CountDownLatch(1)
    var cancelled = false
        private set

    var streamRead = false
        private set

    override fun events(): Stream<OperationEvent<String>> {
        streamRead = true
        failure?.let { throw it }
        return event?.let { Stream.of(it).peek { beforeEvent() } } ?: Stream.empty()
    }

    override fun cancel(): Result<Unit> {
        cancelled = true
        cancellation.countDown()
        return Result.success(Unit)
    }
}

private const val OPERATION_TEST_SECONDS = 5L
