package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.gradle.tooling.BuildCancelledException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

class GradleOperationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(TIMEOUT_SECONDS)
    fun replaysOrderedEventsAndIgnoresUpdatesAfterTheTerminalEvent() {
        val resume = CountDownLatch(1)
        val operation =
            GradleOperation("gradle.import") {
                resume.await()
                publish("gradle.target", OperationPhase.COMPLETED)
                Result.success("gallery")
            }
        val prefix =
            try {
                operation.events().use { it.limit(2).toList() }
            } finally {
                resume.countDown()
            }
        assertEquals(listOf(OperationPhase.QUEUED, OperationPhase.RUNNING), prefix.map { it.phase })

        val history = operation.events().use { it.toList() }
        assertEquals(prefix, history.take(prefix.size))
        assertEquals(
            listOf("gradle.import", "gradle.import", "gradle.target", "gradle.import"),
            history.map { it.stage },
        )
        assertEquals(history.indices.map(Int::toLong), history.map { it.sequence })
        assertEquals(Result.Success("gallery"), history.last().terminal)

        operation.publish("late", OperationPhase.RUNNING)
        assertEquals(history, operation.events().use { it.toList() })
    }

    @Test
    @Timeout(TIMEOUT_SECONDS)
    fun preservesCancellationWhenTheToolingApiProvidesNoText() {
        val operation = GradleOperation<Unit>("gradle.import") { throw BuildCancelledException(null) }
        val event = operation.events().use { it.toList().last() }

        assertEquals(OperationPhase.CANCELLED, event.phase)
        val failure = event.terminal as Result.Failure
        assertEquals("gradle.cancelled", failure.diagnostics.single().code)
        assertEquals("", failure.diagnostics.single().message)
    }

    @Test
    @Timeout(TIMEOUT_SECONDS)
    fun describesAnOperationFailureWhenTheFileSystemProvidesNoText() {
        val archive = URI.create("jar:" + root.resolve("missing-project.zip").toUri() + "!/")
        val operation = GradleOperation("gradle.import") { Result.success(Path.of(archive)) }
        val event = operation.events().use { it.toList().last() }

        assertEquals(OperationPhase.FAILED, event.phase)
        val failure = event.terminal as Result.Failure
        assertEquals("gradle.failed", failure.diagnostics.single().code)
        assertEquals("FileSystemNotFoundException", failure.diagnostics.single().message)
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
