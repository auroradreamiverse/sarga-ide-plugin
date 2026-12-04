package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.stream.Stream
import kotlin.concurrent.withLock

internal class DebugOperation(
    private val native: Operation<DebugSnapshot>,
    private var attachment: DebugAttachment?,
    private val state: DebugSessions,
    private val source: DebugSourceMapper,
    private val launch: DebugLaunchRequest? = null,
) : Operation<DebugSnapshot> {
    override val id: String = native.id
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val history = mutableListOf<OperationEvent<DebugSnapshot>>()

    init {
        Thread.startVirtualThread(::collect)
    }

    override fun events(): Stream<OperationEvent<DebugSnapshot>> =
        Stream.iterate(0) { it + 1 }.map(::eventAt).takeWhile { it != null }.map { checkNotNull(it) }

    override fun cancel(): Result<Unit> = native.cancel()

    private fun collect() {
        try {
            native.events().use { events ->
                val iterator = events.iterator()
                while (iterator.hasNext()) {
                    val event = iterator.next()
                    val projected = project(event)
                    publish(projected)
                    if (projected.terminal != null) {
                        if (event.terminal == null) native.cancel()
                        return
                    }
                }
            }
            fail("The SDK closed the debugger operation without a result.")
        } catch (failure: Exception) {
            fail(failure.message ?: failure.javaClass.simpleName)
        }
    }

    private fun project(event: OperationEvent<DebugSnapshot>): OperationEvent<DebugSnapshot> {
        if (event.operationId != id) return failureEvent(
            id, event.sequence, debugFailure("debug.event-mismatch", "The debugger returned an event for another operation."),
        )
        val terminal = event.terminal
        if (terminal is Result.Failure) return event.copy(snapshot = null)
        val value = (terminal as? Result.Success)?.value ?: event.snapshot ?: return event
        val mapped = source.project(value)
        return when (val accepted = accept(mapped)) {
            is Result.Failure -> failureEvent(id, event.sequence, accepted)
            is Result.Success -> event.copy(
                snapshot = mapped.takeIf { terminal == null },
                terminal = if (terminal != null) Result.success(mapped) else null,
            )
        }
    }

    private fun accept(snapshot: DebugSnapshot): Result<Unit> {
        val existing = attachment
        return if (existing == null) {
            when (val started = state.beginLaunch(requireNotNull(launch), snapshot)) {
                is Result.Failure -> {
                    started
                }

                is Result.Success -> {
                    attachment = started.value
                    Result.success(Unit)
                }
            }
        } else {
            state.accept(existing, snapshot)
        }
    }

    private fun fail(message: String) {
        val next = lock.withLock {
            if (history.lastOrNull()?.terminal != null) return
            history.lastOrNull()?.sequence?.plus(1) ?: 0
        }
        runCatching { native.cancel() }
        publish(failureEvent(id, next, debugFailure("debug.provider", message)))
    }

    private fun publish(event: OperationEvent<DebugSnapshot>) {
        if (event.terminal is Result.Failure) attachment?.let(state::remove)
        lock.withLock {
            history.add(event)
            changed.signalAll()
        }
    }

    private fun eventAt(index: Int): OperationEvent<DebugSnapshot>? = lock.withLock {
        while (history.size <= index && history.lastOrNull()?.terminal == null) changed.await()
        history.getOrNull(index)
    }

    companion object {
        fun rejected(result: Result.Failure): Operation<DebugSnapshot> = object : Operation<DebugSnapshot> {
            override val id: String = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<DebugSnapshot>> = Stream.of(failureEvent(id, 0, result))

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }

        private fun failureEvent(id: String, sequence: Long, failure: Result.Failure): OperationEvent<DebugSnapshot> =
            OperationEvent(id, sequence, "debug.attach", OperationPhase.FAILED, null, emptyList(), failure.diagnostics, failure)
    }
}
