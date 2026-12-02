package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream

internal class SdkOperation<T>(
    private val stage: String,
    action: SdkOperation<T>.() -> Result<T>,
) : Operation<T> {
    override val id: String = UUID.randomUUID().toString()
    private val process = AtomicReference<Process?>()
    private val cancelled = AtomicBoolean()
    private val terminal = CompletableFuture<OperationEvent<T>>()

    init {
        Thread.startVirtualThread {
            val result = try {
                action()
            } catch (failure: Exception) {
                sdkFailure("sdk.operation", failure.message ?: failure.javaClass.simpleName)
            }
            val phase = when {
                cancelled.get() -> OperationPhase.CANCELLED
                result is Result.Success -> OperationPhase.COMPLETED
                else -> OperationPhase.FAILED
            }
            val final = if (phase == OperationPhase.CANCELLED) {
                sdkFailure("sdk.cancelled", "The Sarga SDK operation was cancelled.")
            } else {
                result
            }
            terminal.complete(event(2, phase, final))
        }
    }

    override fun cancel(): Result<Unit> {
        if (!terminal.isDone) {
            cancelled.set(true)
            process.get()?.let(SdkConnection::terminate)
        }
        return Result.success(Unit)
    }

    override fun events(): Stream<OperationEvent<T>> = Stream.concat(
        Stream.of(event(0, OperationPhase.QUEUED), event(1, OperationPhase.RUNNING)),
        Stream.generate { terminal.join() }.limit(1),
    )

    fun execute(connection: SdkConnection, arguments: List<String>, onStart: (Process) -> Unit = {}): SdkReply {
        check(!cancelled.get()) { "The Sarga SDK operation was cancelled." }
        return connection.execute(arguments) { child ->
            attach(child)
            onStart(child)
        }
    }

    fun attach(child: Process) {
        process.set(child)
        if (cancelled.get()) SdkConnection.terminate(child)
    }

    private fun event(sequence: Long, phase: OperationPhase, result: Result<T>? = null): OperationEvent<T> =
        OperationEvent(
            id, sequence, stage, phase, null, emptyList(),
            (result as? Result.Failure)?.diagnostics.orEmpty(), result,
        )
}
