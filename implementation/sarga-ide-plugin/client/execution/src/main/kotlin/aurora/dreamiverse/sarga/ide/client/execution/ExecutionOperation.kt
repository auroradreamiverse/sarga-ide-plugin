package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.stream.Stream
import kotlin.concurrent.withLock

/** Replays one workflow while keeping the cancellation handoff between child operations atomic. */
internal class ExecutionOperation<T>(
    private val stage: String,
    action: ExecutionOperation<T>.() -> Unit,
) : Operation<T> {
    override val id: String = UUID.randomUUID().toString()
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val events = mutableListOf<OperationEvent<T>>()
    private var child: Operation<*>? = null
    private var cancelled = false

    init {
        record(OperationEvent(id, 0, stage, OperationPhase.QUEUED, null, emptyList(), emptyList(), null))
        Thread.startVirtualThread {
            try {
                action()
            } catch (rejection: ExecutionRejection) {
                finish(rejection.failure, rejection.phase)
            } catch (failure: Exception) {
                lock.withLock {
                    if (events.last().terminal == null && !cancelled) runCatching { child?.cancel() }
                }
                finish(problem("execution.provider", failure.message ?: failure.javaClass.simpleName))
            }
        }
    }

    override fun cancel(): Result<Unit> = lock.withLock {
        if (events.last().terminal != null || cancelled) return Result.success(Unit)
        val result = child?.cancel() ?: Result.success(Unit)
        if (result is Result.Success) cancelled = true
        result
    }

    override fun events(): Stream<OperationEvent<T>> =
        Stream.iterate(0) { it + 1 }.map(::eventAt).takeWhile { it != null }.map { checkNotNull(it) }

    fun <R> startChild(start: () -> Operation<R>): Operation<R> = lock.withLock {
        if (cancelled) throw ExecutionRejection(cancellation, OperationPhase.CANCELLED)
        start().also { child = it }
    }

    fun <R : Any> await(operation: Operation<R>, ready: (R) -> Boolean = { false }): R = read(operation) { event ->
        relay(event)
        when (val terminal = event.terminal) {
            is Result.Success -> terminal.value
            is Result.Failure -> throw ExecutionRejection(terminal, event.phase)
            null -> event.snapshot?.takeIf(ready)
        }
    }

    fun finishWith(operation: Operation<T>): Boolean = read(operation) { event ->
        relay(event, event.snapshot, event.terminal)
        event.terminal?.let { lock.withLock { events.last().terminal is Result.Success } }
    }

    fun evidence(name: String, phase: OperationPhase, outputs: List<ArtefactRef>, diagnostics: List<Diagnostic>) {
        record(OperationEvent(id, 0, name, phase, null, outputs, diagnostics, null))
    }

    fun <R> accept(result: Result<R>): R = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> throw ExecutionRejection(result)
    }

    fun approve(grant: ActionGrant?, target: TargetRef, action: String): ActionGrant {
        if (grant == null || !grant.trusted || grant.action != action || grant.workspace != target.workspace ||
            grant.confirmation.isBlank() || grant.selectionFingerprint.isBlank() ||
            grant.selectionFingerprint != target.graphFingerprint
        ) {
            reject("execution.unapproved", "Approve the exact target and $action action before continuing.")
        }
        return grant
    }

    fun reject(code: String, message: String): Nothing = throw ExecutionRejection(problem(code, message))

    fun reject(diagnostics: List<Diagnostic>): Nothing = throw ExecutionRejection(Result.Failure(diagnostics))

    private fun <R, V : Any> read(operation: Operation<R>, acceptEvent: (OperationEvent<R>) -> V?): V {
        operation.events().use { stream ->
            val iterator = stream.iterator()
            while (iterator.hasNext()) {
                val event = iterator.next()
                if (event.operationId != operation.id) {
                    runCatching { operation.cancel() }
                    reject("execution.event-mismatch", "The provider returned an event for a different operation.")
                }
                acceptEvent(event)?.let { return it }
            }
        }
        runCatching { operation.cancel() }
        reject("execution.missing-result", "The provider closed its event stream before returning a result.")
    }

    private fun relay(
        source: OperationEvent<*>,
        snapshot: T? = null,
        terminal: Result<T>? = null,
    ) {
        record(
            OperationEvent(
                id,
                0,
                source.stage,
                source.phase,
                source.progress,
                source.outputs,
                source.diagnostics,
                terminal,
                snapshot,
                source.elapsed,
                source.detail,
            ),
        )
    }

    private fun finish(result: Result.Failure, phase: OperationPhase = OperationPhase.FAILED) {
        record(OperationEvent(id, 0, stage, phase, null, emptyList(), result.diagnostics, result))
    }

    private fun record(event: OperationEvent<T>): Unit = lock.withLock {
        if (events.lastOrNull()?.terminal != null) return
        val numbered = event.copy(sequence = events.size.toLong())
        events.add(
            if (cancelled && event.terminal != null) {
                numbered.copy(phase = OperationPhase.CANCELLED, terminal = cancellation,
                    diagnostics = (event.diagnostics + cancellation.diagnostics).distinct(), snapshot = null)
            } else {
                numbered
            },
        )
        changed.signalAll()
    }

    private fun eventAt(index: Int): OperationEvent<T>? = lock.withLock {
        while (events.size <= index && events.last().terminal == null) changed.await()
        events.getOrNull(index)
    }

    private class ExecutionRejection(
        val failure: Result.Failure,
        val phase: OperationPhase = OperationPhase.FAILED,
    ) : RuntimeException()

    private companion object {
        val cancellation = problem("execution.cancelled", "The execution workflow was cancelled.")

        fun problem(code: String, message: String) =
            Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
    }
}
