package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Duration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.gradle.tooling.BuildCancelledException
import org.gradle.tooling.CancellationToken
import org.gradle.tooling.GradleConnector
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.stream.Stream
import kotlin.concurrent.withLock
import kotlin.streams.asStream

internal class GradleOperation<T>(
    private val stage: String,
    action: GradleOperation<T>.(CancellationToken) -> Result<T>,
) : Operation<T> {
    override val id: String = UUID.randomUUID().toString()
    private val cancellation = GradleConnector.newCancellationTokenSource()
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val history = mutableListOf<OperationEvent<T>>()
    private var done = false

    init {
        publish(stage, OperationPhase.QUEUED)
        Thread.startVirtualThread {
            publish(stage, OperationPhase.RUNNING)
            try {
                val result = action(cancellation.token())
                val phase = if (result is Result.Success) OperationPhase.COMPLETED else OperationPhase.FAILED
                publish(stage, phase, result)
            } catch (cancelled: BuildCancelledException) {
                val problem = gradleDiagnostic("gradle.cancelled", cancelled.message.orEmpty())
                publish(stage, OperationPhase.CANCELLED, Result.failure(listOf(problem)))
            } catch (failure: Exception) {
                val problem = gradleDiagnostic("gradle.failed", gradleMessage(failure))
                publish(stage, OperationPhase.FAILED, Result.failure(listOf(problem)))
            }
        }
    }

    override fun cancel(): Result<Unit> {
        cancellation.cancel()
        return Result.success(Unit)
    }

    override fun events(): Stream<OperationEvent<T>> {
        var index = 0
        return generateSequence { eventAt(index++) }.asStream()
    }

    private fun eventAt(index: Int): OperationEvent<T>? = lock.withLock {
        while (history.size <= index && !done) changed.await()
        history.getOrNull(index)
    }

    fun publish(
        name: String,
        phase: OperationPhase,
        terminal: Result<T>? = null,
        outputs: List<ArtefactRef> = emptyList(),
        diagnostics: List<Diagnostic> = emptyList(),
        elapsed: Duration? = null,
    ) = lock.withLock {
        if (done) return@withLock
        history += OperationEvent(
            id, history.size.toLong(), name, phase, null, outputs,
            diagnostics + (terminal as? Result.Failure)?.diagnostics.orEmpty(), terminal, elapsed = elapsed,
        )
        done = terminal != null
        changed.signalAll()
    }
}

internal fun gradleDiagnostic(code: String, message: String): Diagnostic =
    Diagnostic(code, "error", message, null, null, null)

internal fun gradleMessage(failure: Throwable): String = failure.message ?: failure.javaClass.simpleName
