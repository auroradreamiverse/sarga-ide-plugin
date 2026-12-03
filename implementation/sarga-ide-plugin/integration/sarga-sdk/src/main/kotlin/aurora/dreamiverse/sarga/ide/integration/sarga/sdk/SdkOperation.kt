package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.stream.Stream
import kotlin.concurrent.withLock
import kotlin.streams.asStream

internal class SdkOperation<T>(
    private val stage: String,
    action: SdkOperation<T>.() -> Result<T>,
) : Operation<T> {
    override val id: String = UUID.randomUUID().toString()
    private val process = AtomicReference<Process?>()
    private val cancelled = AtomicBoolean()
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val history = mutableListOf<OperationEvent<T>>()
    private var done = false
    val isCancelled: Boolean get() = cancelled.get()

    init {
        publish(stage, OperationPhase.QUEUED)
        Thread.startVirtualThread {
            publish(stage, OperationPhase.RUNNING)
            val result =
                try {
                    action()
                } catch (failure: Exception) {
                    sdkFailure("sdk.operation", failure)
                }
            finish(result)
        }
    }

    override fun cancel(): Result<Unit> {
        val child =
            lock.withLock {
                if (done) return Result.success(Unit)
                cancelled.set(true)
                process.get()
            }
        child?.let(SdkConnection::terminate)
        return Result.success(Unit)
    }

    override fun events(): Stream<OperationEvent<T>> {
        var index = 0
        return generateSequence { eventAt(index++) }.asStream()
    }

    fun execute(
        connection: SdkConnection,
        arguments: List<String>,
        onStart: (Process) -> Unit = {},
    ): SdkReply {
        check(!isCancelled) { "The Sarga SDK operation was cancelled." }
        val reply =
            connection.execute(arguments) { child ->
                attach(child)
                onStart(child)
            }
        observeNativeExit(reply.exitCode)
        return reply
    }

    fun observeNativeExit(exitCode: Int) {
        if (exitCode == INTERRUPTED_EXIT_CODE) cancel()
    }

    fun attach(child: Process) {
        process.set(child)
        if (isCancelled) SdkConnection.terminate(child)
    }

    fun publish(
        name: String,
        phase: OperationPhase,
        snapshot: T? = null,
        outputs: List<ArtefactRef> = emptyList(),
        diagnostics: List<Diagnostic> = emptyList(),
    ) = lock.withLock {
        if (!done) append(name, phase, snapshot, outputs, diagnostics, null)
    }

    private fun finish(result: Result<T>) =
        lock.withLock {
            val failure = result as? Result.Failure
            val phase =
                when {
                    isCancelled -> OperationPhase.CANCELLED
                    failure == null -> OperationPhase.COMPLETED
                    failure.diagnostics.any { it.code == SDK_CANCELLED_CODE } -> OperationPhase.CANCELLED
                    else -> OperationPhase.FAILED
                }
            val final =
                if (isCancelled) {
                    sdkCancelled()
                } else {
                    result
                }
            append(stage, phase, null, emptyList(), (final as? Result.Failure)?.diagnostics.orEmpty(), final)
            done = true
        }

    private fun eventAt(index: Int): OperationEvent<T>? =
        lock.withLock {
            while (history.size <= index && !done) changed.await()
            history.getOrNull(index)
        }

    private fun append(
        name: String,
        phase: OperationPhase,
        snapshot: T?,
        outputs: List<ArtefactRef>,
        diagnostics: List<Diagnostic>,
        terminal: Result<T>?,
    ) {
        history +=
            OperationEvent(id, history.size.toLong(), name, phase, null, outputs, diagnostics, terminal, snapshot)
        changed.signalAll()
    }

    private companion object {
        const val INTERRUPTED_EXIT_CODE = 130
    }
}
