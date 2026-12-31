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
    private var requestCancellation: (() -> Result<Unit>)? = null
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
        val nativeCancellation =
            lock.withLock {
                if (done) return Result.success(Unit)
                cancelled.set(true)
                requestCancellation
            }
        return if (nativeCancellation != null) {
            nativeCancellation()
        } else {
            process.get()?.let(SdkConnection::terminate)
            Result.success(Unit)
        }
    }

    fun cancelThrough(request: () -> Result<Unit>) {
        val requested =
            lock.withLock {
                requestCancellation = request
                isCancelled
            }
        if (requested) {
            val result = request()
            if (result is Result.Failure) publish(stage, OperationPhase.RUNNING, diagnostics = result.diagnostics)
        }
    }

    override fun events(): Stream<OperationEvent<T>> {
        var index = 0
        return generateSequence { eventAt(index++) }.asStream()
    }

    fun execute(
        connection: SdkConnection,
        arguments: List<String>,
        onErrorLine: ((String) -> Unit)? = null,
        onStart: (Process) -> Unit = {},
    ): SdkReply {
        check(!isCancelled) { "The Sarga SDK operation was cancelled." }
        val reply =
            connection.execute(arguments, onErrorLine = onErrorLine) { child ->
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
        progress: Int? = null,
        detail: String? = null,
    ) = lock.withLock {
        if (!done) {
            append(
                name,
                phase,
                snapshot,
                outputs,
                diagnostics,
                terminal = null,
                progress = progress,
                detail = detail,
            )
        }
    }

    fun finishNative(
        phase: OperationPhase,
        result: Result<T>,
        outputs: List<ArtefactRef>,
        diagnostics: List<Diagnostic>,
    ) = lock.withLock {
        if (!done) {
            append(stage, phase, null, outputs, diagnostics, result)
            done = true
        }
    }

    private fun finish(result: Result<T>) =
        lock.withLock {
            if (done) return@withLock
            val failure = result as? Result.Failure
            val stoppedLocally = isCancelled && requestCancellation == null
            val phase =
                when {
                    stoppedLocally -> OperationPhase.CANCELLED
                    failure == null -> OperationPhase.COMPLETED
                    failure.diagnostics.any { it.code == SDK_CANCELLED_CODE } -> OperationPhase.CANCELLED
                    else -> OperationPhase.FAILED
                }
            val final = if (stoppedLocally) sdkCancelled() else result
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
        progress: Int? = null,
        detail: String? = null,
    ) {
        history +=
            OperationEvent(
                id,
                history.size.toLong(),
                name,
                phase,
                progress,
                outputs,
                diagnostics,
                terminal,
                snapshot,
                detail = detail,
            )
        changed.signalAll()
    }

    private companion object {
        const val INTERRUPTED_EXIT_CODE = 130
    }
}
