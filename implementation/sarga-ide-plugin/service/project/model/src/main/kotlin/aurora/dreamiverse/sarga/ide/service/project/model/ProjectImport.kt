package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.stream.Stream
import kotlin.concurrent.withLock

internal class ProjectImport(
    private val source: Operation<GradleBuildModel>,
    private val accept: (GradleBuildModel) -> Result<ProjectSnapshot>,
    private val finish: (Result<ProjectSnapshot>) -> Unit,
) : Operation<ProjectSnapshot> {
    override val id: String = source.id
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val history = mutableListOf<OperationEvent<ProjectSnapshot>>()

    fun start() {
        Thread.startVirtualThread {
            try {
                source.events().use { events ->
                    val iterator = events.iterator()
                    while (iterator.hasNext()) {
                        val event = iterator.next()
                        val terminal = event.terminal
                        if (terminal == null) {
                            publish(event.projectEvent(null))
                            continue
                        }
                        val result = when (terminal) {
                            is Result.Success -> accept(terminal.value)
                            is Result.Failure -> terminal
                        }
                        complete(event.projectEvent(result), result)
                        break
                    }
                }
                if (history.lastOrNull()?.terminal == null) {
                    fail("Gradle ended the import without a terminal result.")
                }
            } catch (failure: Exception) {
                if (history.lastOrNull()?.terminal == null) {
                    fail(failure.message ?: failure.javaClass.simpleName)
                }
            }
        }
    }

    override fun events(): Stream<OperationEvent<ProjectSnapshot>> =
        Stream.iterate(0) { it + 1 }.map(::eventAt).takeWhile { it != null }.map { checkNotNull(it) }

    override fun cancel(): Result<Unit> = source.cancel()

    private fun eventAt(index: Int): OperationEvent<ProjectSnapshot>? = lock.withLock {
        while (history.size <= index && history.lastOrNull()?.terminal == null) changed.await()
        history.getOrNull(index)
    }

    private fun publish(event: OperationEvent<ProjectSnapshot>) = lock.withLock {
        history.add(event)
        changed.signalAll()
    }

    private fun complete(event: OperationEvent<ProjectSnapshot>, result: Result<ProjectSnapshot>) {
        finish(result)
        publish(event)
    }

    private fun fail(message: String) {
        val result = projectFailure("project.import-failed", message)
        complete(failedEvent(id, history.size.toLong(), result), result)
    }

    private fun OperationEvent<GradleBuildModel>.projectEvent(
        result: Result<ProjectSnapshot>?,
    ): OperationEvent<ProjectSnapshot> {
        val failed = result as? Result.Failure
        val rejected = failed != null && phase == OperationPhase.COMPLETED
        return OperationEvent(
            operationId, sequence, stage, if (rejected) OperationPhase.FAILED else phase, progress, outputs,
            if (rejected) diagnostics + failed.diagnostics else diagnostics, result,
        )
    }

    companion object {
        fun rejected(result: Result.Failure): Operation<ProjectSnapshot> = object : Operation<ProjectSnapshot> {
            override val id = UUID.randomUUID().toString()

            override fun events(): Stream<OperationEvent<ProjectSnapshot>> = Stream.of(failedEvent(id, 0, result))

            override fun cancel(): Result<Unit> = Result.success(Unit)
        }

        private fun failedEvent(id: String, sequence: Long, result: Result.Failure): OperationEvent<ProjectSnapshot> =
            OperationEvent(id, sequence, "gradle.import", OperationPhase.FAILED, null, emptyList(), result.diagnostics, result)
    }
}
