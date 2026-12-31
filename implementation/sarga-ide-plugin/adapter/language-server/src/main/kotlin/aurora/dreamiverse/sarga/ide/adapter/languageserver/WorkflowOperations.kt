package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.jsonrpc.CompletableFutures
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.services.LanguageClient
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class WorkflowRequest<T>(val input: T, val progressToken: String? = null)

internal data class WorkflowReply<T>(
    val value: T?,
    val diagnostics: List<Diagnostic>,
    val operationId: String? = null,
    val phase: OperationPhase? = null,
)

internal data class WorkflowProgress<T>(
    val operationId: String,
    val sequence: Long,
    val stage: String,
    val phase: OperationPhase,
    val progress: Int?,
    val outputs: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
    val snapshot: T?,
    val elapsed: Duration?,
    val detail: String?,
)

internal data class ActiveWorkflowView(
    val id: String,
    val workspace: WorkspaceRef?,
    val progress: ActiveWorkflowProgress?,
)

internal data class ActiveWorkflowProgress(
    val sequence: Long,
    val stage: String,
    val phase: OperationPhase,
    val percent: Int?,
    val outputs: List<ArtefactRef>,
    val diagnostics: List<Diagnostic>,
)

internal class WorkflowOperations(
    private val executor: Executor,
    private val client: () -> LanguageClient?,
    private val ready: () -> Boolean,
) : AutoCloseable {
    private val active = ConcurrentHashMap<String, ActiveWorkflow>()
    private val closed = AtomicBoolean()

    fun <T> read(work: () -> Result<T>): CompletableFuture<WorkflowReply<T>> =
        CompletableFutures.computeAsync(executor) { cancelled ->
            requireOpen()
            val result = work()
            cancelled.checkCanceled()
            reply(result)
        }

    fun <T> readCancellable(work: (() -> Unit) -> Result<T>): CompletableFuture<WorkflowReply<T>> {
        val response = CompletableFuture<WorkflowReply<T>>()
        val checkpoint = {
            if (response.isCancelled || closed.get()) {
                throw protocolError(ResponseErrorCode.RequestCancelled, "The project view request was cancelled.")
            }
        }
        val task =
            object : FutureTask<WorkflowReply<T>>({
                requireOpen()
                checkpoint()
                val result = work(checkpoint)
                checkpoint()
                reply(result)
            }) {
                override fun done() {
                    if (isCancelled) return
                    try {
                        response.complete(get())
                    } catch (failure: ExecutionException) {
                        response.completeExceptionally(failure.cause ?: failure)
                    }
                }
            }
        response.whenComplete { _, _ -> if (response.isCancelled) task.cancel(true) }
        executor.execute(task)
        return response
    }

    fun <T> run(
        token: String?,
        accepted: (T) -> Unit = {},
        workspace: WorkspaceRef? = null,
        work: () -> Result<Operation<T>>,
    ): CompletableFuture<WorkflowReply<T>> {
        val response = CompletableFuture<WorkflowReply<T>>()
        val running = AtomicReference<Operation<T>?>()
        response.whenComplete { _, _ ->
            if (response.isCancelled) running.get()?.cancel()
        }
        executor.execute {
            try {
                if (response.isCancelled) return@execute
                requireOpen()
                when (val started = work()) {
                    is Result.Failure -> response.complete(reply(started))
                    is Result.Success -> {
                        val operation = started.value
                        running.set(operation)
                        val workflow = ActiveWorkflow(operation, workspace)
                        active[operation.id] = workflow
                        try {
                            if (response.isCancelled || closed.get()) {
                                operation.cancel()
                                response.completeExceptionally(protocolError(ResponseErrorCode.RequestCancelled, "The operation was cancelled."))
                            } else {
                                response.complete(collect(operation, workflow, token, accepted, response))
                            }
                        } finally {
                            active.remove(operation.id, workflow)
                        }
                    }
                }
            } catch (failure: Exception) {
                running.get()?.let { runCatching { it.cancel() } }
                response.completeExceptionally(failure)
            }
        }
        return response
    }

    fun cancel(id: String): Result<Unit> =
        active[id]?.operation?.cancel()
            ?: workspaceFailure("operation.unavailable", "Select an active operation from this editor session.")

    fun cancelWorkspace(root: java.net.URI) {
        active.values.filter { it.workspace?.root == root }.forEach { runCatching { it.operation.cancel() } }
    }

    fun active(
        id: String,
        workspace: WorkspaceRef?,
    ): Result<ActiveWorkflowView> {
        val selected = active[id]
        return if (selected == null || (workspace != null && workspace != selected.workspace)) {
            workspaceFailure("operation.unavailable", "Select an active operation in this editor workspace.")
        } else {
            Result.success(ActiveWorkflowView(id, selected.workspace, selected.progress.get()))
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) active.values.forEach { runCatching { it.operation.cancel() } }
    }

    private fun <T> collect(
        operation: Operation<T>,
        workflow: ActiveWorkflow,
        token: String?,
        accepted: (T) -> Unit,
        response: CompletableFuture<WorkflowReply<T>>,
    ): WorkflowReply<T> {
        operation.events().use { stream ->
            val events = stream.iterator()
            while (events.hasNext()) {
                val event = events.next()
                if (response.isCancelled || closed.get()) {
                    throw protocolError(ResponseErrorCode.RequestCancelled, "The operation was cancelled.")
                }
                if (event.operationId != operation.id) break
                workflow.progress.set(
                    ActiveWorkflowProgress(
                        event.sequence,
                        event.stage,
                        event.phase,
                        event.progress,
                        event.outputs,
                        event.diagnostics,
                    ),
                )
                token?.let { progress(it, event) }
                val terminal = event.terminal ?: continue
                if (terminal is Result.Success) accepted(terminal.value)
                return reply(terminal, operation.id, event.phase)
            }
        }
        operation.cancel()
        return reply(
            workspaceFailure("operation.missing-result", "The operation ended without a matching result."),
            operation.id,
            OperationPhase.FAILED,
        )
    }

    private fun <T> progress(
        token: String,
        event: OperationEvent<T>,
    ) {
        val payload =
            WorkflowProgress(
                event.operationId,
                event.sequence,
                event.stage,
                event.phase,
                event.progress,
                event.outputs,
                event.diagnostics,
                event.snapshot,
                event.elapsed,
                event.detail,
            )
        client()?.notifyProgress(ProgressParams(Either.forLeft(token), Either.forRight(payload)))
    }

    private class ActiveWorkflow(
        val operation: Operation<*>,
        val workspace: WorkspaceRef?,
        val progress: AtomicReference<ActiveWorkflowProgress?> = AtomicReference(),
    )

    private fun requireOpen() {
        if (closed.get()) throw protocolError(ResponseErrorCode.InvalidRequest, "The editor session is closed.")
        if (!ready()) throw protocolError(ResponseErrorCode.ServerNotInitialized, "Initialize the editor session before using Sarga workflows.")
    }

    private fun <T> reply(result: Result<T>, id: String? = null, phase: OperationPhase? = null): WorkflowReply<T> =
        when (result) {
            is Result.Success -> WorkflowReply(result.value, emptyList(), id, phase)
            is Result.Failure -> WorkflowReply(null, result.diagnostics, id, phase)
        }
}

internal fun protocolError(
    code: ResponseErrorCode,
    message: String,
) = ResponseErrorException(ResponseError(code, message, null))
